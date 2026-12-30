#!/usr/bin/env python3
"""
Trainer deterministico L1.5 Decision Router (Python stdlib + NumPy, zero sklearn/scipy).

Caratteristiche:
- Vocabolario esplicito sparso (word 1..2-gram + char_wb 3..5-gram), ZERO feature hashing FNV-1a.
- Preprocessing 1:1 replicabile in Kotlin (`Normalizer.Form.NFD` + strip Mn + `[a-z0-9]` tokens).
- Split stratificato deterministico (seed=42) con casi critici reali forzati in test split.
- Multinomial Logistic Regression L2-regolarizzata con pesi classe bilanciati (Adam).
- Temperature scaling + calibrazione soglie conservative su validation split.
- Verifica round-trip ricaricando `decision_router_v1.json` da disco + export `golden_vectors.json`.
"""

from __future__ import annotations

import json
import math
import random
import re
import shutil
import unicodedata
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path

import numpy as np

LABELS = [
    "NAVIGATE",
    "APP_OPEN",
    "SETTINGS_OPEN",
    "SETTINGS_TOGGLE",
    "MEDIA_CTRL",
    "VOLUME_CTRL",
    "MUSIC_PLAY",
    "MSG_DRAFT",
    "UNKNOWN",
]
LABEL_TO_IDX = {lbl: i for i, lbl in enumerate(LABELS)}
UNKNOWN_IDX = LABEL_TO_IDX["UNKNOWN"]

NEGATION_GUARD_REGEX = r"\b(non|smetti|evita|annulla|senza)\b"
NEGATION_RE = re.compile(NEGATION_GUARD_REGEX, re.IGNORECASE)

SEED = 42
MAX_FEATURES = 2500
MIN_DF = 2
WEIGHT_PRUNE_EPS = 0.002

FORCE_TEST_TEXTS = {
    "avvuia navigazione verso casa",
    "avvuia navigazione verso casa di teresa",
    "avvia navigaziome verso casa usando here we go",
    "portami a via roma 10",
    "portami a alba",
    "non accendere il wifi",
    "blabla comando assurdo inesistente",
    "chiama mamma",
    "metti un timer di 5 minuti",
}

GOLDEN_CANDIDATES = [
    "avvuia navigazione verso casa",
    "avvuia navigazione verso casa di teresa",
    "avvia navigaziome verso casa usando here we go",
    "avvia viaggio verso casa",
    "viaggia verso casa",
    "portami a via Roma 10",
    "portami a Alba",
    "portami a Fano",
    "vorrei raggiungere la stazione di Bologna",
    "navigate to Florence",
    "apri spotify",
    "apir navigatore",
    "apri telegram",
    "apri impostazioni wifi",
    "impostazioni baterria",
    "open display settings",
    "accendi il wifi",
    "spegnii bluetooth",
    "turn off wifi",
    "metti in pausa",
    "prosimo brano",
    "alza il volume",
    "silenzia il volume",
    "metti Bohemian Rhapsody su Spotify",
    "metti \"samurai\"",
    "riproduci \"samurai\"",
    "fammi sentire i samurai",
    "metti i samurai",
    "riprodcuci Queen su spotifi",
    "scrivi un messaggio a Teresa che arrivo",
    "dcrivi a teresita ti amo",
    "manda messagio a Luca su telegrma",
    "non accendere il wifi",
    "evita di attivare il wifi",
    "annulla la navigazione",
    "chiama mamma",
    "metti un timer di 5 minuti",
    "blabla comando assurdo inesistente",
]

ROOT = Path(__file__).resolve().parents[2]
DATASET_PATH = Path(__file__).resolve().parent / "seed_dataset_it_en.jsonl"
ARTIFACTS_DIR = Path(__file__).resolve().parent / "artifacts"
ASSET_MODEL_PATH = ROOT / "app" / "src" / "main" / "assets" / "models" / "decision_router_v1.json"
TEST_GOLDEN_PATH = ROOT / "app" / "src" / "test" / "resources" / "l15" / "golden_vectors.json"


def normalize_text(text: str) -> str:
    """Identico a quello che usera Kotlin: lowercase -> NFD -> strip Mn -> non-[a-z0-9] to space."""
    low = text.lower()
    nfd = unicodedata.normalize("NFD", low)
    no_acc = "".join(ch for ch in nfd if unicodedata.category(ch) != "Mn")
    cleaned = re.sub(r"[^a-z0-9]+", " ", no_acc)
    return re.sub(r"\s+", " ", cleaned).strip()


def extract_feature_counts(norm_text: str) -> Counter[str]:
    counts: Counter[str] = Counter()
    if not norm_text:
        return counts
    tokens = norm_text.split(" ")
    for t in tokens:
        counts[f"w:{t}"] += 1
    for i in range(len(tokens) - 1):
        counts[f"w:{tokens[i]} {tokens[i + 1]}"] += 1
    for t in tokens:
        if len(t) < 2:
            continue
        padded = f" {t} "
        plen = len(padded)
        for n in (3, 4, 5):
            if plen < n:
                continue
            for j in range(plen - n + 1):
                counts[f"c:{padded[j:j + n]}"] += 1
    return counts


def load_dataset(path: Path) -> list[dict]:
    rows: list[dict] = []
    seen: set[str] = set()
    with path.open("r", encoding="utf-8") as f:
        for line_no, raw in enumerate(f, start=1):
            s = raw.strip()
            if not s:
                continue
            obj = json.loads(s)
            lbl = obj["label"]
            if lbl not in LABEL_TO_IDX:
                raise ValueError(f"Line {line_no}: unknown label {lbl!r}")
            norm = normalize_text(obj["text"])
            if not norm or norm in seen:
                continue
            seen.add(norm)
            rows.append({
                "text": obj["text"],
                "norm": norm,
                "label": lbl,
                "label_idx": LABEL_TO_IDX[lbl],
                "group": obj.get("group", ""),
            })
    return rows


def stratified_split(rows: list[dict], seed: int = SEED) -> tuple[list[dict], list[dict], list[dict]]:
    rng = random.Random(seed)
    by_label: dict[str, list[dict]] = defaultdict(list)
    test_rows: list[dict] = []
    val_rows: list[dict] = []
    train_rows: list[dict] = []

    forced_test_by_label: dict[str, int] = defaultdict(int)
    for r in rows:
        if r["norm"] in FORCE_TEST_TEXTS:
            test_rows.append(r)
            forced_test_by_label[r["label"]] += 1
        else:
            by_label[r["label"]].append(r)

    for lbl in LABELS:
        bucket = by_label[lbl]
        rng.shuffle(bucket)
        total_lbl = len(bucket) + forced_test_by_label[lbl]
        target_test = max(1, round(total_lbl * 0.15))
        need_test = max(0, target_test - forced_test_by_label[lbl])
        target_val = max(1, round(total_lbl * 0.15))

        test_rows.extend(bucket[:need_test])
        val_rows.extend(bucket[need_test:need_test + target_val])
        train_rows.extend(bucket[need_test + target_val:])

    return train_rows, val_rows, test_rows


def build_vocabulary(train_rows: list[dict]) -> tuple[list[str], np.ndarray]:
    df: Counter[str] = Counter()
    for r in train_rows:
        feats = extract_feature_counts(r["norm"])
        for term in feats:
            df[term] += 1

    kept = [(term, cnt) for term, cnt in df.items() if cnt >= MIN_DF]
    # Deterministico: df decrescente, poi ordine lessicografico
    kept.sort(key=lambda kv: (-kv[1], kv[0]))
    kept = kept[:MAX_FEATURES]

    n_train = len(train_rows)
    terms = [t for t, _ in kept]
    idf = np.array(
        [math.log((1.0 + n_train) / (1.0 + cnt)) + 1.0 for _, cnt in kept],
        dtype=np.float64,
    )
    return terms, idf


def vectorize_rows(rows: list[dict], term_to_idx: dict[str, int], idf: np.ndarray) -> np.ndarray:
    x = np.zeros((len(rows), len(idf)), dtype=np.float64)
    for row_i, r in enumerate(rows):
        counts = extract_feature_counts(r["norm"])
        for term, cnt in counts.items():
            idx = term_to_idx.get(term)
            if idx is not None:
                x[row_i, idx] = (1.0 + math.log(cnt)) * idf[idx]
        norm = np.linalg.norm(x[row_i])
        if norm > 0.0:
            x[row_i] /= norm
    return x


def softmax_rows(logits: np.ndarray) -> np.ndarray:
    shifted = logits - np.max(logits, axis=1, keepdims=True)
    exps = np.exp(shifted)
    return exps / np.sum(exps, axis=1, keepdims=True)


def fit_multinomial_logreg(
    x_train: np.ndarray,
    y_train: np.ndarray,
    n_classes: int,
    reg: float,
    lr: float = 0.05,
    steps: int = 550,
) -> tuple[np.ndarray, np.ndarray]:
    n, d = x_train.shape
    w = np.zeros((n_classes, d), dtype=np.float64)
    b = np.zeros(n_classes, dtype=np.float64)

    class_counts = np.bincount(y_train, minlength=n_classes).astype(np.float64)
    class_weights = np.where(class_counts > 0, n / (n_classes * class_counts), 0.0)
    sample_w = class_weights[y_train]
    sw_sum = float(np.sum(sample_w))

    y_oh = np.zeros((n, n_classes), dtype=np.float64)
    y_oh[np.arange(n), y_train] = 1.0

    # Adam optimizer (deterministico)
    mw = np.zeros_like(w)
    vw = np.zeros_like(w)
    mb = np.zeros_like(b)
    vb = np.zeros_like(b)
    beta1, beta2, eps = 0.9, 0.999, 1e-8

    for t in range(1, steps + 1):
        logits = x_train @ w.T + b
        probs = softmax_rows(logits)
        diff = (probs - y_oh) * (sample_w[:, None] / sw_sum)
        grad_w = diff.T @ x_train + reg * w
        grad_b = np.sum(diff, axis=0)

        mw = beta1 * mw + (1.0 - beta1) * grad_w
        vw = beta2 * vw + (1.0 - beta2) * (grad_w * grad_w)
        mb = beta1 * mb + (1.0 - beta1) * grad_b
        vb = beta2 * vb + (1.0 - beta2) * (grad_b * grad_b)

        mw_hat = mw / (1.0 - beta1 ** t)
        vw_hat = vw / (1.0 - beta2 ** t)
        mb_hat = mb / (1.0 - beta1 ** t)
        vb_hat = vb / (1.0 - beta2 ** t)

        w -= lr * mw_hat / (np.sqrt(vw_hat) + eps)
        b -= lr * mb_hat / (np.sqrt(vb_hat) + eps)

    return w, b


def weighted_nll(logits: np.ndarray, y: np.ndarray, temperature: float) -> float:
    probs = softmax_rows(logits / temperature)
    p_true = np.clip(probs[np.arange(len(y)), y], 1e-12, 1.0)
    return float(-np.mean(np.log(p_true)))


def calibrate_temperature(logits_val: np.ndarray, y_val: np.ndarray) -> float:
    best_t = 1.0
    best_nll = float("inf")
    for t in np.linspace(0.25, 3.0, 111):
        nll = weighted_nll(logits_val, y_val, float(t))
        if nll < best_nll:
            best_nll = nll
            best_t = float(t)
    # Raffinamento locale
    for t in np.linspace(max(0.15, best_t - 0.1), best_t + 0.1, 41):
        nll = weighted_nll(logits_val, y_val, float(t))
        if nll < best_nll:
            best_nll = nll
            best_t = float(t)
    return round(best_t, 4)


def predict_from_bundle(bundle: dict, text: str) -> dict:
    """Riferimento esatto che Kotlin replichera bit-identico sul JSON esportato."""
    norm = normalize_text(text)
    neg_re = re.compile(bundle["negation_guard_regex"], re.IGNORECASE)
    neg_blocked = bool(neg_re.search(norm))

    labels: list[str] = bundle["labels"]
    terms: list[str] = bundle["terms"]
    term_to_idx = bundle.setdefault("_term_to_idx", {t: i for i, t in enumerate(terms)})
    idf: list[float] = bundle["idf"]
    bias: list[float] = bundle["bias"]
    sparse_weights: list[list[list]] = bundle["sparse_weights"]
    temp: float = float(bundle["temperature"])
    thresholds: dict = bundle["thresholds"]

    counts = extract_feature_counts(norm)
    vec: dict[int, float] = {}
    sq_sum = 0.0
    for term, cnt in counts.items():
        idx = term_to_idx.get(term)
        if idx is not None:
            v = (1.0 + math.log(cnt)) * idf[idx]
            vec[idx] = v
            sq_sum += v * v
    if sq_sum > 0.0:
        inv_norm = 1.0 / math.sqrt(sq_sum)
        for k in list(vec.keys()):
            vec[k] *= inv_norm

    n_cls = len(labels)
    logits = [float(bias[c]) for c in range(n_cls)]
    for c in range(n_cls):
        acc = logits[c]
        for idx, weight in sparse_weights[c]:
            xv = vec.get(idx)
            if xv is not None:
                acc += xv * weight
        logits[c] = acc

    scaled = [lg / temp for lg in logits]
    m_lg = max(scaled)
    exps = [math.exp(v - m_lg) for v in scaled]
    s_exp = sum(exps)
    probs = [e / s_exp for e in exps]

    order = sorted(range(n_cls), key=lambda c: probs[c], reverse=True)
    top1_idx, top2_idx = order[0], order[1]
    top1_lbl = labels[top1_idx]
    top1_p = probs[top1_idx]
    margin = probs[top1_idx] - probs[top2_idx]

    if neg_blocked:
        accepted = False
        final_label = "UNKNOWN"
        reason = "NEGATION_GUARD"
    elif top1_lbl == "UNKNOWN":
        accepted = False
        final_label = "UNKNOWN"
        reason = "PREDICTED_UNKNOWN"
    else:
        thr = thresholds[top1_lbl]
        if top1_p >= thr["min_prob"] and margin >= thr["min_margin"]:
            accepted = True
            final_label = top1_lbl
            reason = "ACCEPTED"
        else:
            accepted = False
            final_label = "UNKNOWN"
            reason = "LOW_CONFIDENCE" if top1_p < thr["min_prob"] else "LOW_MARGIN"

    return {
        "text": text,
        "norm": norm,
        "top1_label": top1_lbl,
        "top1_prob": top1_p,
        "margin": margin,
        "negation_blocked": neg_blocked,
        "accepted": accepted,
        "final_label": final_label,
        "reason": reason,
        "probs": probs,
    }


def evaluate_bundle(bundle: dict, rows: list[dict]) -> dict:
    n_cls = len(LABELS)
    conf_mat = np.zeros((n_cls, n_cls), dtype=int)

    accepted_total = 0
    accepted_correct = 0
    unk_total = 0
    unk_escalated = 0
    errors: list[dict] = []

    for r in rows:
        pred = predict_from_bundle(bundle, r["text"])
        ti = r["label_idx"]
        pi = LABEL_TO_IDX[pred["final_label"]]
        conf_mat[ti, pi] += 1

        if r["label"] == "UNKNOWN":
            unk_total += 1
            if not pred["accepted"]:
                unk_escalated += 1
            else:
                errors.append({"true": r["label"], "pred": pred["final_label"], "p": round(pred["top1_prob"], 3), "text": r["text"], "reason": "FALSE_ACCEPT_UNK"})
        else:
            if pred["accepted"]:
                accepted_total += 1
                if pred["final_label"] == r["label"]:
                    accepted_correct += 1
                else:
                    errors.append({"true": r["label"], "pred": pred["final_label"], "p": round(pred["top1_prob"], 3), "text": r["text"], "reason": "WRONG_ACCEPT"})
            else:
                errors.append({"true": r["label"], "pred": f"ESC({pred['top1_label']})", "p": round(pred["top1_prob"], 3), "text": r["text"], "reason": pred["reason"]})

    # Also count false-accept UNKNOWN in accepted precision!
    total_accepted_all = accepted_total + (unk_total - unk_escalated)
    accepted_precision = (accepted_correct / total_accepted_all) if total_accepted_all > 0 else 1.0
    non_unk_total = len(rows) - unk_total
    accepted_coverage = (accepted_total / non_unk_total) if non_unk_total > 0 else 0.0
    unknown_esc_rate = (unk_escalated / unk_total) if unk_total > 0 else 1.0

    # Macro F1 (raw final decision)
    f1s = []
    for c in range(n_cls):
        tp = int(conf_mat[c, c])
        fp = int(np.sum(conf_mat[:, c]) - tp)
        fn = int(np.sum(conf_mat[c, :]) - tp)
        prec = tp / (tp + fp) if (tp + fp) > 0 else 0.0
        rec = tp / (tp + fn) if (tp + fn) > 0 else 0.0
        f1s.append((2.0 * prec * rec / (prec + rec)) if (prec + rec) > 0 else 0.0)
    macro_f1 = float(np.mean(f1s))

    return {
        "accepted_total": total_accepted_all,
        "accepted_correct": accepted_correct,
        "accepted_precision": round(accepted_precision, 4),
        "accepted_coverage": round(accepted_coverage, 4),
        "unknown_total": unk_total,
        "unknown_escalated": unk_escalated,
        "unknown_escalation_rate": round(unknown_esc_rate, 4),
        "macro_f1": round(macro_f1, 4),
        "confusion_matrix": conf_mat.tolist(),
        "errors": errors,
    }


def tune_thresholds(bundle_base: dict, val_rows: list[dict]) -> dict[str, dict[str, float]]:
    thresholds = {
        lbl: {"min_prob": 0.78, "min_margin": 0.25}
        for lbl in LABELS if lbl != "UNKNOWN"
    }
    bundle_tmp = dict(bundle_base)
    bundle_tmp["thresholds"] = thresholds

    # Per ogni classe attiva, se su validation compare un falso positivo alziamo gradualmente min_prob
    for lbl in LABELS:
        if lbl == "UNKNOWN":
            continue
        while thresholds[lbl]["min_prob"] <= 0.95:
            fp_found = False
            for r in val_rows:
                pred = predict_from_bundle(bundle_tmp, r["text"])
                if pred["accepted"] and pred["final_label"] == lbl and r["label"] != lbl:
                    fp_found = True
                    break
            if not fp_found:
                break
            thresholds[lbl]["min_prob"] = round(thresholds[lbl]["min_prob"] + 0.02, 2)
    return thresholds


def main() -> None:
    rows = load_dataset(DATASET_PATH)
    train_rows, val_rows, test_rows = stratified_split(rows, seed=SEED)
    print(f"Dataset deduplicato: {len(rows)} | train={len(train_rows)} val={len(val_rows)} test={len(test_rows)}")

    terms, idf = build_vocabulary(train_rows)
    term_to_idx = {t: i for i, t in enumerate(terms)}
    print(f"Vocabolario esplicito: {len(terms)} termini (min_df={MIN_DF}, max_features={MAX_FEATURES})")

    x_train = vectorize_rows(train_rows, term_to_idx, idf)
    x_val = vectorize_rows(val_rows, term_to_idx, idf)
    y_train = np.array([r["label_idx"] for r in train_rows], dtype=np.int64)
    y_val = np.array([r["label_idx"] for r in val_rows], dtype=np.int64)

    best_cfg = None
    best_score = -1.0
    for reg in (1e-4, 3e-4, 1e-3, 3e-3, 1e-2):
        w, b = fit_multinomial_logreg(x_train, y_train, len(LABELS), reg=reg)
        logits_val = x_val @ w.T + b
        temp = calibrate_temperature(logits_val, y_val)
        nll = weighted_nll(logits_val, y_val, temp)
        preds_val = np.argmax(logits_val, axis=1)
        acc = float(np.mean(preds_val == y_val))
        score = acc - 0.1 * nll
        print(f"  reg={reg:<7g} val_acc={acc:.4f} val_nll={nll:.4f} T={temp:.4f}")
        if score > best_score:
            best_score = score
            best_cfg = (reg, w, b, temp)

    assert best_cfg is not None
    reg_best, w_best, b_best, temp_best = best_cfg
    print(f"Scelto: reg={reg_best} temperature={temp_best}")

    sparse_weights: list[list[list]] = []
    nz_count = 0
    for c in range(len(LABELS)):
        entries = []
        for idx in range(len(terms)):
            wv = float(w_best[c, idx])
            if abs(wv) >= WEIGHT_PRUNE_EPS:
                entries.append([idx, round(wv, 4)])
        nz_count += len(entries)
        sparse_weights.append(entries)

    bundle_base = {
        "schema_version": 1,
        "model_id": "decision_router_v1",
        "created_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "labels": LABELS,
        "preprocessing": {
            "lowercase": True,
            "strip_accents_nfd": True,
            "word_ngram_min": 1,
            "word_ngram_max": 2,
            "char_wb_ngram_min": 3,
            "char_wb_ngram_max": 5,
            "sublinear_tf": True,
            "l2_normalize": True,
        },
        "temperature": temp_best,
        "negation_guard_regex": NEGATION_GUARD_REGEX,
        "thresholds": {lbl: {"min_prob": 0.78, "min_margin": 0.25} for lbl in LABELS if lbl != "UNKNOWN"},
        "terms": terms,
        "idf": [round(float(v), 5) for v in idf],
        "bias": [round(float(v), 5) for v in b_best],
        "sparse_weights": sparse_weights,
        "metrics": {},
    }

    thresholds = tune_thresholds(bundle_base, val_rows)
    bundle_base.pop("_term_to_idx", None)
    bundle_base["thresholds"] = thresholds

    # Rimuovi eventuale cache interna e serializza
    ARTIFACTS_DIR.mkdir(parents=True, exist_ok=True)
    out_model_path = ARTIFACTS_DIR / "decision_router_v1.json"

    # Primo salvataggio provvisorio per calcolare metriche reali da round-trip disco
    bundle_base["metrics"] = {
        "n_train": len(train_rows),
        "n_val": len(val_rows),
        "n_test": len(test_rows),
        "vocab_size": len(terms),
        "nonzero_weights": nz_count,
        "accepted_precision": 0.0,
        "accepted_coverage": 0.0,
        "unknown_escalation_rate": 0.0,
        "macro_f1": 0.0,
        "json_bytes": 1,
    }
    out_model_path.write_text(json.dumps(bundle_base, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")

    # Round-trip load da disco
    reloaded = json.loads(out_model_path.read_text(encoding="utf-8"))
    val_report = evaluate_bundle(reloaded, val_rows)
    test_report = evaluate_bundle(reloaded, test_rows)

    bundle_base["metrics"] = {
        "n_train": len(train_rows),
        "n_val": len(val_rows),
        "n_test": len(test_rows),
        "vocab_size": len(terms),
        "nonzero_weights": nz_count,
        "accepted_precision": test_report["accepted_precision"],
        "accepted_coverage": test_report["accepted_coverage"],
        "unknown_escalation_rate": test_report["unknown_escalation_rate"],
        "macro_f1": test_report["macro_f1"],
        "json_bytes": 0,
    }
    serialized = json.dumps(bundle_base, ensure_ascii=False, separators=(",", ":"))
    bundle_base["metrics"]["json_bytes"] = len(serialized.encode("utf-8"))
    # Secondo pass per fissare json_bytes esatto
    serialized = json.dumps(bundle_base, ensure_ascii=False, separators=(",", ":"))
    bundle_base["metrics"]["json_bytes"] = len(serialized.encode("utf-8"))
    serialized = json.dumps(bundle_base, ensure_ascii=False, separators=(",", ":"))
    out_model_path.write_text(serialized, encoding="utf-8")
    actual_bytes = out_model_path.stat().st_size

    # Genera golden vectors dal bundle ricaricato da disco
    final_bundle = json.loads(out_model_path.read_text(encoding="utf-8"))
    golden_items = []
    for txt in GOLDEN_CANDIDATES:
        pred = predict_from_bundle(final_bundle, txt)
        golden_items.append({
            "text": txt,
            "norm": pred["norm"],
            "expected_top1_label": pred["top1_label"],
            "expected_final_label": pred["final_label"],
            "expected_accepted": pred["accepted"],
            "expected_negation_blocked": pred["negation_blocked"],
            "expected_probs": [round(float(p), 6) for p in pred["probs"]],
        })
    golden_path = ARTIFACTS_DIR / "golden_vectors.json"
    golden_path.write_text(
        json.dumps({"model_id": "decision_router_v1", "labels": LABELS, "vectors": golden_items}, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )

    # Copia asset e test fixture nell'app Android
    ASSET_MODEL_PATH.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(out_model_path, ASSET_MODEL_PATH)
    TEST_GOLDEN_PATH.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(golden_path, TEST_GOLDEN_PATH)

    print("\n=== VAL REPORT ===")
    print(f"accepted_precision={val_report['accepted_precision']:.4f} ({val_report['accepted_correct']}/{val_report['accepted_total']}) | coverage={val_report['accepted_coverage']:.4f} | unk_esc={val_report['unknown_escalation_rate']:.4f} ({val_report['unknown_escalated']}/{val_report['unknown_total']}) | macro_f1={val_report['macro_f1']:.4f}")
    print("\n=== TEST REPORT (ROUND-TRIP DA JSON) ===")
    print(f"accepted_precision={test_report['accepted_precision']:.4f} ({test_report['accepted_correct']}/{test_report['accepted_total']}) | coverage={test_report['accepted_coverage']:.4f} | unk_esc={test_report['unknown_escalation_rate']:.4f} ({test_report['unknown_escalated']}/{test_report['unknown_total']}) | macro_f1={test_report['macro_f1']:.4f}")
    print(f"model_size={actual_bytes} bytes ({actual_bytes / 1024.0:.1f} KiB) | nonzero_weights={nz_count}")
    print("thresholds:", json.dumps(thresholds))

    print("\n=== CONFUSION MATRIX (TEST) ===")
    header = "TRUE \\ PRED".ljust(16) + " ".join(lbl[:5].rjust(5) for lbl in LABELS)
    print(header)
    for i, lbl in enumerate(LABELS):
        row_s = " ".join(f"{v:5d}" for v in test_report["confusion_matrix"][i])
        print(f"{lbl:<16}{row_s}")

    if test_report["errors"]:
        print("\n=== TEST ESCALATIONS / ERRORS ===")
        for e in test_report["errors"]:
            print(f"  [{e['reason']}] true={e['true']} pred={e['pred']} p={e['p']} | {e['text']}")

    print("\n=== CRITICAL PROBES ===")
    critical_expectations = {
        "avvuia navigazione verso casa": ("NAVIGATE", True),
        "avvuia navigazione verso casa di teresa": ("NAVIGATE", True),
        "avvia navigaziome verso casa usando here we go": ("NAVIGATE", True),
        "avvia viaggio verso casa": ("NAVIGATE", True),
        "viaggia verso casa": ("NAVIGATE", True),
        "portami a via Roma 10": ("NAVIGATE", True),
        "portami a Alba": ("NAVIGATE", True),
        'metti "samurai"': ("MUSIC_PLAY", True),
        'riproduci "samurai"': ("MUSIC_PLAY", True),
        "fammi sentire i samurai": ("MUSIC_PLAY", True),
        "metti i samurai": ("MUSIC_PLAY", True),
        "dcrivi a teresita ti amo": ("MSG_DRAFT", True),
        "metti un timer di 5 minuti": ("UNKNOWN", False),
        "non accendere il wifi": ("UNKNOWN", False),
        "blabla comando assurdo inesistente": ("UNKNOWN", False),
        "chiama mamma": ("UNKNOWN", False),
    }
    for txt, (exp_lbl, exp_acc) in critical_expectations.items():
        p = predict_from_bundle(final_bundle, txt)
        ok = (p["final_label"] == exp_lbl and p["accepted"] == exp_acc)
        print(f"  {'OK' if ok else 'FAIL'} | {txt!r} -> final={p['final_label']} accepted={p['accepted']} top1={p['top1_label']} p={p['top1_prob']:.3f} margin={p['margin']:.3f} ({p['reason']})")
        assert ok, f"Critical probe failed for {txt!r}: got {p}"

    assert actual_bytes < 500_000, f"Model JSON too large: {actual_bytes} bytes"
    assert test_report["accepted_precision"] >= 0.97, f"Precision too low: {test_report['accepted_precision']}"
    assert test_report["unknown_escalation_rate"] >= 0.90, f"UNKNOWN escalation too low: {test_report['unknown_escalation_rate']}"
    print("\nTUTTI GLI ASSERT FASE 1 VERDI.")


if __name__ == "__main__":
    main()
