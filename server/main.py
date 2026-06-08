"""
Proxy: recebe o JSON do app Android e chama a API Anthropic.
Autenticacao: SQLite + JWT + aprovacao admin. Compativel com Python 3.9.
"""
import contextlib
import json
import os
import re
import secrets
import sqlite3
from datetime import datetime, timedelta, timezone
from typing import Any, Dict, List, Optional

import anthropic
import jwt
from dotenv import load_dotenv
from fastapi import Depends, FastAPI, HTTPException, Header
from fastapi.middleware.cors import CORSMiddleware
from jwt.exceptions import ExpiredSignatureError, InvalidTokenError
from passlib.context import CryptContext
from pydantic import BaseModel, field_validator
from starlette import status
from starlette.responses import JSONResponse

load_dotenv()

# --- Config ---
DB_PATH = os.environ.get("AUTH_DB_PATH", os.path.join(os.path.dirname(__file__), "auth.db"))
JWT_SECRET = os.environ.get("JWT_SECRET", "").strip()
JWT_EXPIRE_DAYS = int(os.environ.get("JWT_EXPIRE_DAYS", "7"))
ADMIN_API_KEY = os.environ.get("ADMIN_API_KEY", "").strip()
ANTHROPIC_KEY = "ANTHROPIC_API_KEY"

pwd_context = CryptContext(schemes=["bcrypt"], deprecated="auto")

# --- DB ---


@contextlib.contextmanager
def get_conn() -> Any:
    conn = sqlite3.connect(DB_PATH)
    try:
        conn.row_factory = sqlite3.Row
        yield conn
        conn.commit()
    finally:
        conn.close()


def init_db() -> None:
    d = os.path.dirname(DB_PATH)
    if d and not os.path.isdir(d):
        os.makedirs(d, exist_ok=True)
    with get_conn() as conn:
        conn.execute(
            """
            CREATE TABLE IF NOT EXISTS users (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                email TEXT UNIQUE NOT NULL COLLATE NOCASE,
                password_hash TEXT NOT NULL,
                is_approved INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL
            );
            """
        )
        conn.execute(
            """
            CREATE TABLE IF NOT EXISTS demonstrations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                profile TEXT NOT NULL,
                question_text TEXT NOT NULL,
                question_key TEXT NOT NULL,
                options_json TEXT NOT NULL,
                answer TEXT NOT NULL,
                input_type TEXT NOT NULL,
                required INTEGER NOT NULL DEFAULT 0,
                block_fingerprint TEXT NOT NULL,
                context_tokens_json TEXT NOT NULL,
                verified INTEGER NOT NULL DEFAULT 1,
                source TEXT NOT NULL,
                created_at TEXT NOT NULL
            );
            """
        )
        conn.execute(
            """
            CREATE TABLE IF NOT EXISTS model_versions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                profile TEXT NOT NULL,
                version TEXT NOT NULL,
                model_json TEXT NOT NULL,
                metrics_json TEXT NOT NULL,
                is_active INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL
            );
            """
        )


def get_inspect_auth_mode() -> str:
    if JWT_SECRET:
        return "jwt"
    if os.environ.get("PROXY_BEARER_TOKEN", "").strip():
        return "bearer"
    return "none"


# --- Models ---


class InspectRequest(BaseModel):
    profile: str
    visibleTexts: List[str]
    rulesJson: Optional[Dict[str, Any]] = None
    systemPrompt: str


class InspectVisionRequest(BaseModel):
    profile: str
    visibleTexts: List[str]
    screenshotBase64: str
    step: Optional[int] = 0


class UserRegister(BaseModel):
    email: str
    password: str

    @field_validator("email")
    @classmethod
    def email_ok(cls, v: str) -> str:
        v = v.strip().lower()
        if "@" not in v or len(v) < 3:
            raise ValueError("email invalido")
        return v

    @field_validator("password")
    @classmethod
    def pass_ok(cls, v: str) -> str:
        if len(v) < 6:
            raise ValueError("senha minimo 6 caracteres")
        return v


class UserLogin(BaseModel):
    email: str
    password: str


class ApproveBody(BaseModel):
    email: str

    @field_validator("email")
    @classmethod
    def ap_email_ok(cls, v: str) -> str:
        return v.strip().lower()


class DemoExampleIn(BaseModel):
    profile: str
    questionText: str
    questionKey: str
    options: List[str]
    answer: str
    inputType: str
    required: bool = False
    blockFingerprint: str
    contextTokens: List[str] = []
    verified: bool = True
    source: str = "observed"
    timestampMs: Optional[int] = None


class LearningTrainIn(BaseModel):
    profile: str
    minSamples: int = 2


class LearningPredictIn(BaseModel):
    profile: str
    questionText: str
    options: List[str]
    inputType: str
    required: bool = False
    contextTokens: List[str] = []
    minConfidence: float = 0.86


# --- Auth helpers ---


def _hash_pwd(plain: str) -> str:
    return pwd_context.hash(plain[:72])


def _verify_pwd(plain: str, hashed: str) -> bool:
    return pwd_context.verify(plain[:72], hashed)


def _create_jwt(sub_email: str) -> str:
    now = datetime.now(timezone.utc)
    exp = now + timedelta(days=JWT_EXPIRE_DAYS)
    payload: Dict[str, Any] = {
        "sub": sub_email,
        "exp": exp,
        "iat": now,
    }
    return jwt.encode(payload, JWT_SECRET, algorithm="HS256")


def _decode_jwt(token: str) -> str:
    try:
        p = jwt.decode(token, JWT_SECRET, algorithms=["HS256"])
        sub = p.get("sub")
        if not isinstance(sub, str) or not sub:
            raise HTTPException(status_code=401, detail="Token invalido")
        return sub.lower()
    except ExpiredSignatureError:
        raise HTTPException(status_code=401, detail="Sessao expirada, faca login de novo")
    except InvalidTokenError:
        raise HTTPException(status_code=401, detail="Token invalido")


def _get_user_by_email(conn: Any, email: str) -> Optional[sqlite3.Row]:
    r = conn.execute("SELECT * FROM users WHERE email = ? COLLATE NOCASE", (email.lower().strip(),)).fetchone()
    return r


def _require_jwt_approved(authorization: Optional[str] = Header(default=None)) -> str:
    """Retorna o email aprovado ou levanta HTTPException."""
    if not authorization or authorization[:7].lower() != "bearer ":
        raise HTTPException(
            status_code=401,
            detail="Nao autenticado. Faca login no app.",
        )
    token = authorization[7:].strip()
    email = _decode_jwt(token)
    with get_conn() as conn:
        u = _get_user_by_email(conn, email)
        if not u:
            raise HTTPException(status_code=401, detail="Usuario inexistente")
        if not int(u["is_approved"]):
            raise HTTPException(
                status_code=status.HTTP_403_FORBIDDEN,
                detail="pending_approval",
            )
    return email


def _require_admin(x_admin_key: Optional[str] = Header(default=None, alias="X-Admin-Key")) -> None:
    if not ADMIN_API_KEY:
        raise HTTPException(status_code=503, detail="ADMIN_API_KEY nao configurada no servidor")
    if not x_admin_key or not secrets.compare_digest(x_admin_key.strip(), ADMIN_API_KEY):
        raise HTTPException(status_code=403, detail="Admin recusado")


def _require_proxy_bearer(authorization: Optional[str] = Header(default=None)) -> None:
    expected = os.environ.get("PROXY_BEARER_TOKEN", "").strip()
    if not expected:
        return
    if not authorization or authorization[:7].lower() != "bearer ":
        raise HTTPException(status_code=401, detail="Unauthorized")
    got = authorization[7:].strip()
    if not secrets.compare_digest(got, expected):
        raise HTTPException(status_code=401, detail="Unauthorized")


def verify_inspect_auth(authorization: Optional[str] = Header(default=None)) -> None:
    mode = get_inspect_auth_mode()
    if mode == "none":
        return
    if mode == "jwt":
        _require_jwt_approved(authorization=authorization)
    else:
        _require_proxy_bearer(authorization=authorization)


def _extract_answer_json(text: str) -> Dict[str, str]:
    text = text.strip()
    if not text:
        return {"answer": "MANUAL_REVIEW"}
    # Modelo por vezes envolve em ```json ... ```
    if text.startswith("```"):
        text = re.sub(r"^```(?:json)?\s*", "", text, flags=re.IGNORECASE).strip()
        text = re.sub(r"\s*```\s*$", "", text).strip()
    try:
        obj = json.loads(text)
        if isinstance(obj, dict) and "answer" in obj:
            return {"answer": str(obj["answer"]).strip()}
    except json.JSONDecodeError:
        pass
    brace = text.find("{")
    if brace != -1:
        depth = 0
        for i in range(brace, len(text)):
            if text[i] == "{":
                depth += 1
            elif text[i] == "}":
                depth -= 1
                if depth == 0:
                    try:
                        obj = json.loads(text[brace : i + 1])
                        if isinstance(obj, dict) and "answer" in obj:
                            return {"answer": str(obj["answer"]).strip()}
                    except json.JSONDecodeError:
                        pass
                    break
    m = re.search(r"\{[^{}]*\"answer\"[^{}]*\}", text, re.DOTALL)
    if m:
        try:
            obj = json.loads(m.group())
            if isinstance(obj, dict) and "answer" in obj:
                return {"answer": str(obj["answer"]).strip()}
        except json.JSONDecodeError:
            pass
    return {"answer": "MANUAL_REVIEW"}


def _vision_fallback(reason: str) -> Dict[str, Any]:
    return {
        "action": "manual_review",
        "answer": "",
        "xPercent": 0.0,
        "yPercent": 0.0,
        "confidence": 0.0,
        "reason": reason,
    }


def _coerce_vision_dict(d: Dict[str, Any]) -> Dict[str, Any]:
    act = str(d.get("action", "manual_review")).strip().lower()
    if act in ("tap", "scroll", "stop", "manual_review"):
        pass
    elif act == "manual":
        act = "manual_review"
    else:
        act = "manual_review"
    try:
        conf = float(d.get("confidence", 0) or 0)
    except (TypeError, ValueError):
        conf = 0.0
    conf = max(0.0, min(1.0, conf))
    try:
        xp = float(d.get("xPercent", 0) or 0)
    except (TypeError, ValueError):
        xp = 0.0
    try:
        yp = float(d.get("yPercent", 0) or 0)
    except (TypeError, ValueError):
        yp = 0.0
    return {
        "action": act,
        "answer": str(d.get("answer", "")).strip(),
        "xPercent": max(0.0, min(100.0, xp)),
        "yPercent": max(0.0, min(100.0, yp)),
        "confidence": conf,
        "reason": str(d.get("reason", "")).strip(),
    }


def _extract_vision_json(text: str) -> Dict[str, Any]:
    text = text.strip()
    if not text:
        return _vision_fallback("empty model output")
    if text.startswith("```"):
        text = re.sub(r"^```(?:json)?\s*", "", text, flags=re.IGNORECASE).strip()
        text = re.sub(r"\s*```\s*$", "", text).strip()
    try:
        obj = json.loads(text)
        if isinstance(obj, dict) and "action" in obj:
            return _coerce_vision_dict(obj)
    except json.JSONDecodeError:
        pass
    brace = text.find("{")
    if brace != -1:
        depth = 0
        for i in range(brace, len(text)):
            if text[i] == "{":
                depth += 1
            elif text[i] == "}":
                depth -= 1
                if depth == 0:
                    try:
                        obj = json.loads(text[brace : i + 1])
                        if isinstance(obj, dict) and "action" in obj:
                            return _coerce_vision_dict(obj)
                    except json.JSONDecodeError:
                        pass
                    break
    return _vision_fallback("could not parse vision JSON")


def _vision_system_prompt(profile: str) -> str:
    p = (profile or "").strip().upper()
    manual_text = ""
    try:
        base = os.path.join(os.path.dirname(__file__), "manuals")
        path = os.path.join(base, f"{p}.md")
        if os.path.isfile(path):
            with open(path, "r", encoding="utf-8") as f:
                manual_text = f.read().strip()
    except Exception:
        manual_text = ""

    header = (
        "You are controlling an Android app assistant that fills Safeguard property inspection forms.\n"
        f"Inspection profile: {profile}\n"
        "You will receive:\n"
        "1) A screenshot of the current Safeguard form screen\n"
        "2) Accessibility visibleTexts, which may be incomplete or misleading\n\n"
        "Your job:\n"
        "- Identify the current question being asked\n"
        "- Identify the available answer options\n"
        "- Choose the safest correct answer based on the inspection profile\n"
        "- Return a tap location using percentage coordinates (0-100) of screen width/height "
        "for the center of the correct option/control\n"
        "- If you need to reveal more options, return scroll\n"
    )
    fi_rules = """
Rules for FI_OCCUPIED:
- Property is occupied
- Vacancy = No
- Occupied = Yes
- Contact made = No unless explicitly stated
- Spoke with occupant = No unless explicitly stated
- Damages = No unless clearly visible or stated
- Grass over 6 inches = No unless clearly visible or stated
- Property condition = Fair unless a better specific option is clearly required
- Utilities on = Yes
- Property secure = Yes
- Access gained = No
- Do not continue into Comments section
- If the screen is Comments or asks for notes/comments, return action stop
- If confidence is low, return manual_review

Return JSON only on one line or a single JSON object:
{
  "action": "tap" | "scroll" | "stop" | "manual_review",
  "answer": "exact answer if applicable",
  "xPercent": 0-100,
  "yPercent": 0-100,
  "confidence": 0-1,
  "reason": "short reason"
}
"""
    if p == "FI_OCCUPIED":
        system = header + fi_rules
    else:
        system = (
            header
            + "Apply the inspection profile name conservatively. If unsure, return manual_review. "
            + "Same JSON schema as above.\n"
        )

    if manual_text:
        system += "\n\nPROFILE MANUAL (follow these rules when relevant):\n" + manual_text + "\n"
    return system


def _normalize_question_key(text: str) -> str:
    t = (text or "").strip().lower()
    t = re.sub(r"\?.*$", "", t)
    t = re.sub(r"[^a-z0-9 ]+", " ", t)
    t = re.sub(r"\s+", " ", t).strip()
    return t[:140]


def _load_active_model(conn: Any, profile: str) -> Optional[Dict[str, Any]]:
    row = conn.execute(
        """
        SELECT version, model_json
        FROM model_versions
        WHERE profile = ? AND is_active = 1
        ORDER BY id DESC
        LIMIT 1
        """,
        (profile.upper().strip(),),
    ).fetchone()
    if not row:
        return None
    try:
        model = json.loads(row["model_json"])
    except json.JSONDecodeError:
        return None
    if not isinstance(model, dict):
        return None
    model["_version"] = row["version"]
    return model


def _build_policy_model(rows: List[sqlite3.Row], min_samples: int) -> Dict[str, Any]:
    # Aprendizagem orientada a demonstrações mais recentes para evitar "memória antiga"
    # dominar respostas recém-corrigidas pelo usuário.
    recent_window = 12
    min_required = max(1, min_samples)
    grouped_question: Dict[str, List[sqlite3.Row]] = {}
    grouped_fingerprint: Dict[str, List[sqlite3.Row]] = {}
    for r in rows:
        key = (r["question_key"] or "").strip()
        answer = (r["answer"] or "").strip()
        if not key or not answer:
            continue
        grouped_question.setdefault(key, []).append(r)
        fp = (r["block_fingerprint"] or "").strip()
        if fp:
            grouped_fingerprint.setdefault(fp, []).append(r)

    def build_entry(group_rows: List[sqlite3.Row], identity: str, question_key: str) -> Optional[Dict[str, Any]]:
        if not group_rows:
            return None
        ordered = sorted(group_rows, key=lambda row: int(row["id"]))
        recent = ordered[-recent_window:]
        if len(recent) < min_required:
            return None
        counts: Dict[str, int] = {}
        for row in recent:
            ans = (row["answer"] or "").strip()
            if not ans:
                continue
            counts[ans] = counts.get(ans, 0) + 1
        if not counts:
            return None
        latest_answer = (recent[-1]["answer"] or "").strip()
        if not latest_answer:
            return None
        # Prioriza o que o usuário fez por último; se ficou inconsistente,
        # a confiança cai e o app abstém (skip seguro) em vez de clicar errado.
        latest_count = counts.get(latest_answer, 0)
        confidence = float(latest_count) / float(len(recent)) if recent else 0.0
        return {
            "id": identity,
            "question_key": question_key,
            "answer": latest_answer,
            "confidence": confidence,
            "total_recent": len(recent),
            "counts_recent": counts,
            "latest_id": int(recent[-1]["id"]),
        }

    entries_by_question: Dict[str, Dict[str, Any]] = {}
    entries_by_fingerprint: Dict[str, Dict[str, Any]] = {}
    for key, group_rows in grouped_question.items():
        entry = build_entry(group_rows, identity=key, question_key=key)
        if entry is not None:
            entries_by_question[key] = entry
    for fp, group_rows in grouped_fingerprint.items():
        question_key = (group_rows[-1]["question_key"] or "").strip()
        entry = build_entry(group_rows, identity=fp, question_key=question_key)
        if entry is not None:
            entries_by_fingerprint[fp] = entry
    return {
        "entries_by_question": entries_by_question,
        "entries_by_fingerprint": entries_by_fingerprint,
        "sample_count": len(rows),
        "recent_window": recent_window,
        "trained_at": datetime.now(timezone.utc).isoformat(),
    }


def _predict_from_model(model: Dict[str, Any], req: LearningPredictIn) -> Dict[str, Any]:
    options = [str(o).strip() for o in req.options if str(o).strip()]
    options_l = {o.lower(): o for o in options}
    entries_by_question = model.get("entries_by_question", {})
    entries_by_fingerprint = model.get("entries_by_fingerprint", {})
    if not isinstance(entries_by_question, dict):
        entries_by_question = {}
    if not isinstance(entries_by_fingerprint, dict):
        entries_by_fingerprint = {}
    if not entries_by_question and not entries_by_fingerprint:
        return {"answer": "", "confidence": 0.0, "source": "no_model"}

    qk = _normalize_question_key(req.questionText)
    normalized_options = [str(o).strip().lower() for o in req.options if str(o).strip()]
    fp_raw = f"{qk}|{(req.inputType or '').strip().upper()}|{bool(req.required)}|{'||'.join(normalized_options)}"
    fp = _sha256_hex(fp_raw)[:24]

    entry = entries_by_fingerprint.get(fp)
    source = "model_fingerprint"
    if entry is None:
        entry = entries_by_question.get(qk)
        source = "model_question"
    if entry is None:
        # fallback simples por similaridade textual de question_key
        candidates = []
        for k, v in entries_by_question.items():
            if not isinstance(k, str) or not isinstance(v, dict):
                continue
            if qk and (qk in k or k in qk):
                candidates.append((len(k), v))
        if candidates:
            candidates.sort(key=lambda x: x[0], reverse=True)
            entry = candidates[0][1]
            source = "model_question_partial"
    if not isinstance(entry, dict):
        return {"answer": "", "confidence": 0.0, "source": "no_entry"}

    answer = str(entry.get("answer", "")).strip()
    conf = float(entry.get("confidence", 0.0) or 0.0)
    if not answer or conf < float(req.minConfidence):
        return {"answer": "", "confidence": conf, "source": "abstain_low_confidence"}

    if options_l and answer.lower() not in options_l:
        # segurança: nunca prever opção que não está visível no bloco atual.
        return {"answer": "", "confidence": conf, "source": "abstain_not_in_options"}

    return {"answer": options_l.get(answer.lower(), answer), "confidence": conf, "source": source}


def _sha256_hex(text: str) -> str:
    import hashlib

    return hashlib.sha256(text.encode("utf-8")).hexdigest()


# --- App ---

init_db()
app = FastAPI(title="SafeguardAssistant proxy")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


@app.get("/health")
def health() -> Dict[str, str]:
    return {"status": "ok"}


@app.on_event("startup")
def _startup() -> None:
    init_db()
    mode = get_inspect_auth_mode()
    if mode == "none" and ANTHROPIC_KEY in os.environ and os.environ.get(ANTHROPIC_KEY, "").strip():
        print("AVISO: /inspect publico (sem JWT nem PROXY_BEARER) — so para dev local!")


# --- Auth routes (precisam JWT_SECRET) ---


def _auth_available() -> bool:
    return bool(JWT_SECRET)


@app.post("/auth/register")
def auth_register(body: UserRegister) -> JSONResponse:
    if not _auth_available():
        raise HTTPException(
            status_code=503,
            detail="Registro desabilitado: defina JWT_SECRET no servidor",
        )
    with get_conn() as conn:
        ex = _get_user_by_email(conn, body.email)
        if ex:
            raise HTTPException(status_code=409, detail="Email ja cadastrado")
        conn.execute(
            "INSERT INTO users (email, password_hash, is_approved, created_at) VALUES (?,?,?,?)",
            (body.email.lower(), _hash_pwd(body.password), 0, datetime.now(timezone.utc).isoformat()),
        )
    return JSONResponse(
        {"ok": True, "message": "Cadastro recebido. Aguarde aprovacao de um administrador."},
        status_code=201,
    )


@app.post("/auth/login")
def auth_login(body: UserLogin) -> Dict[str, Any]:
    if not _auth_available():
        raise HTTPException(status_code=503, detail="Login desabilitado: defina JWT_SECRET no servidor")
    with get_conn() as conn:
        u = _get_user_by_email(conn, body.email.strip().lower())
        if not u or not _verify_pwd(body.password, u["password_hash"]):
            raise HTTPException(status_code=401, detail="Email ou senha incorretos")
        if not int(u["is_approved"]):
            raise HTTPException(
                status_code=status.HTTP_403_FORBIDDEN,
                detail="pending_approval",
            )
    token = _create_jwt(u["email"].lower() if isinstance(u["email"], str) else u["email"])
    if isinstance(token, bytes):
        token = token.decode("utf-8")
    return {"access_token": token, "token_type": "bearer"}


# --- Admin ---


@app.get("/admin/pending")
def admin_list_pending(_: None = Depends(_require_admin)) -> Dict[str, Any]:
    with get_conn() as conn:
        rows = conn.execute(
            "SELECT email, created_at FROM users WHERE is_approved = 0 ORDER BY id ASC",
        ).fetchall()
    return {"emails": [{"email": r["email"], "created_at": r["created_at"]} for r in rows]}


@app.post("/admin/approve")
def admin_approve(body: ApproveBody, _: None = Depends(_require_admin)) -> Dict[str, Any]:
    with get_conn() as conn:
        e = body.email.strip().lower()
        cur = conn.execute("UPDATE users SET is_approved = 1 WHERE email = ? COLLATE NOCASE", (e,))
        if cur.rowcount == 0:
            raise HTTPException(status_code=404, detail="Email nao encontrado")
    return {"ok": True, "message": f"Aprovado: {e}"}


# --- Learning from demonstrations (auth required) ---


@app.post("/learning/demo", dependencies=[Depends(verify_inspect_auth)])
def learning_demo(body: DemoExampleIn) -> Dict[str, Any]:
    profile = body.profile.upper().strip()
    question_text = body.questionText.strip()
    question_key = _normalize_question_key(body.questionKey or body.questionText)
    answer = body.answer.strip()
    if not profile or not question_text or not question_key or not answer:
        raise HTTPException(status_code=400, detail="invalid demonstration payload")
    options = [str(o).strip() for o in body.options if str(o).strip()]
    context_tokens = [str(t).strip().lower() for t in body.contextTokens if str(t).strip()]
    ts = datetime.now(timezone.utc).isoformat()
    with get_conn() as conn:
        conn.execute(
            """
            INSERT INTO demonstrations (
                profile, question_text, question_key, options_json, answer, input_type,
                required, block_fingerprint, context_tokens_json, verified, source, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                profile,
                question_text,
                question_key,
                json.dumps(options, ensure_ascii=False),
                answer,
                body.inputType.strip().upper(),
                1 if body.required else 0,
                body.blockFingerprint.strip()[:64],
                json.dumps(context_tokens, ensure_ascii=False),
                1 if body.verified else 0,
                body.source.strip()[:40],
                ts,
            ),
        )
    return {"ok": True}


@app.post("/learning/train", dependencies=[Depends(verify_inspect_auth)])
def learning_train(body: LearningTrainIn) -> Dict[str, Any]:
    profile = body.profile.upper().strip()
    min_samples = max(1, int(body.minSamples))
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT id, question_key, answer, block_fingerprint
            FROM demonstrations
            WHERE profile = ? AND verified = 1
            ORDER BY id ASC
            """,
            (profile,),
        ).fetchall()
        model = _build_policy_model(rows, min_samples=min_samples)
        entries_q = model.get("entries_by_question", {})
        entries_fp = model.get("entries_by_fingerprint", {})
        version = datetime.now(timezone.utc).strftime("%Y%m%d%H%M%S")
        # baseline metric: training coverage
        distinct_questions = len({(r["question_key"] or "").strip() for r in rows if (r["question_key"] or "").strip()})
        covered_questions = len(entries_q) if isinstance(entries_q, dict) else 0
        metrics = {
            "sample_count": len(rows),
            "distinct_questions": distinct_questions,
            "covered_questions": covered_questions,
            "covered_fingerprints": len(entries_fp) if isinstance(entries_fp, dict) else 0,
            "coverage": (float(covered_questions) / float(distinct_questions)) if distinct_questions > 0 else 0.0,
            "min_samples": min_samples,
        }
        conn.execute("UPDATE model_versions SET is_active = 0 WHERE profile = ?", (profile,))
        conn.execute(
            """
            INSERT INTO model_versions (profile, version, model_json, metrics_json, is_active, created_at)
            VALUES (?, ?, ?, ?, 1, ?)
            """,
            (
                profile,
                version,
                json.dumps(model, ensure_ascii=False),
                json.dumps(metrics, ensure_ascii=False),
                datetime.now(timezone.utc).isoformat(),
            ),
        )
    return {"ok": True, "profile": profile, "version": version, "metrics": metrics}


@app.post("/learning/predict", dependencies=[Depends(verify_inspect_auth)])
def learning_predict(body: LearningPredictIn) -> Dict[str, Any]:
    profile = body.profile.upper().strip()
    with get_conn() as conn:
        model = _load_active_model(conn, profile)
    if not model:
        return {"answer": "", "confidence": 0.0, "source": "no_model", "modelVersion": ""}
    pred = _predict_from_model(model, body)
    return {
        "answer": pred.get("answer", ""),
        "confidence": float(pred.get("confidence", 0.0) or 0.0),
        "source": str(pred.get("source", "model")),
        "modelVersion": str(model.get("_version", "")),
    }


@app.get("/learning/evaluate/{profile}", dependencies=[Depends(verify_inspect_auth)])
def learning_evaluate(profile: str) -> Dict[str, Any]:
    p = profile.upper().strip()
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT id, question_key, answer, options_json
            FROM demonstrations
            WHERE profile = ? AND verified = 1
            ORDER BY id ASC
            """,
            (p,),
        ).fetchall()
        model = _load_active_model(conn, p)
    if not rows:
        return {"profile": p, "samples": 0, "accuracy": 0.0, "abstain_rate": 1.0}
    if not model:
        return {"profile": p, "samples": len(rows), "accuracy": 0.0, "abstain_rate": 1.0}
    ok = 0
    abstain = 0
    for r in rows:
        options = []
        try:
            options = json.loads(r["options_json"] or "[]")
            if not isinstance(options, list):
                options = []
        except json.JSONDecodeError:
            options = []
        req = LearningPredictIn(
            profile=p,
            questionText=r["question_key"] or "",
            options=[str(o) for o in options if str(o).strip()],
            inputType="UNKNOWN",
            required=False,
            contextTokens=[],
            minConfidence=0.0,
        )
        pred = _predict_from_model(model, req)
        ans = str(pred.get("answer", "") or "").strip()
        if not ans:
            abstain += 1
            continue
        if ans.lower() == str(r["answer"] or "").strip().lower():
            ok += 1
    total = len(rows)
    attempted = total - abstain
    acc = float(ok) / float(attempted) if attempted > 0 else 0.0
    return {
        "profile": p,
        "samples": total,
        "attempted": attempted,
        "accuracy": acc,
        "abstain_rate": float(abstain) / float(total) if total > 0 else 1.0,
        "modelVersion": str(model.get("_version", "")),
    }


@app.post("/admin/learning/reset/{profile}")
def admin_learning_reset_profile(profile: str, _: None = Depends(_require_admin)) -> Dict[str, Any]:
    p = profile.upper().strip()
    if not p:
        raise HTTPException(status_code=400, detail="profile vazio")
    with get_conn() as conn:
        demos = conn.execute("DELETE FROM demonstrations WHERE profile = ?", (p,)).rowcount
        models = conn.execute("DELETE FROM model_versions WHERE profile = ?", (p,)).rowcount
    return {"ok": True, "profile": p, "deleted_demonstrations": demos, "deleted_models": models}


@app.post("/admin/learning/reset-all")
def admin_learning_reset_all(_: None = Depends(_require_admin)) -> Dict[str, Any]:
    with get_conn() as conn:
        demos = conn.execute("DELETE FROM demonstrations").rowcount
        models = conn.execute("DELETE FROM model_versions").rowcount
    return {"ok": True, "profile": "ALL", "deleted_demonstrations": demos, "deleted_models": models}


# --- Inspect (auth: JWT, bearer estatico, ou nenhum em dev) ---


@app.post("/inspect", dependencies=[Depends(verify_inspect_auth)])
def inspect(body: InspectRequest) -> Dict[str, str]:
    api_key = os.environ.get("ANTHROPIC_API_KEY", "").strip()
    if not api_key:
        raise HTTPException(status_code=500, detail="ANTHROPIC_API_KEY missing")

    model = os.environ.get("ANTHROPIC_MODEL", "claude-haiku-4-5").strip()

    lines = body.visibleTexts or []
    numbered = "\n".join(f"{i + 1:3d}. {line}" for i, line in enumerate(lines))

    user_block = (
        "You are reading a mobile property inspection form. Each line below is one string "
        "from the Android accessibility tree (order is not guaranteed; duplicates may appear).\n\n"
        "TASK — do this mentally, then output JSON only:\n"
        "1) Find the ONE primary question or field that most needs an answer now "
        "(look for question marks, labels like 'Required', incomplete 'Select', "
        "or yes/no groups that look unanswered next to a prompt).\n"
        "2) List which candidate ANSWER strings from the SAME screen appear as separate lines "
        "and could be tapped (e.g. Yes, No, Occupied, Not For Sale). Ignore toolbar: Camera, Gallery, "
        "Label, Badge, QUEUE, Stations, photo slot names.\n"
        "3) Pick exactly ONE answer that is a substring or exact match of a visible line, "
        "following the system rules JSON when it applies.\n"
        "4) If you cannot name the question you are answering and a safe option, return MANUAL_REVIEW.\n\n"
        "Return a single JSON object, one line, with this shape:\n"
        '{"question_focus":"short quote of the question you chose or empty",'
        '"answer":"Yes"} or {"question_focus":"","answer":"MANUAL_REVIEW"}\n\n'
        "NUMBERED LINES:\n"
        + numbered
    )

    client = anthropic.Anthropic(api_key=api_key)
    try:
        msg = client.messages.create(
            model=model,
            max_tokens=512,
            system=body.systemPrompt.strip(),
            messages=[{"role": "user", "content": user_block}],
        )
    except Exception as e:
        raise HTTPException(status_code=502, detail=str(e)) from e

    parts: List[str] = []
    for block in msg.content:
        btype = getattr(block, "type", None)
        if btype == "text":
            parts.append(getattr(block, "text", ""))
    combined = "\n".join(parts)
    out = _extract_answer_json(combined)
    if os.environ.get("INSPECT_LOG_MODEL", "").strip() in ("1", "true", "yes"):
        qm = re.search(r'"question_focus"\s*:\s*"((?:[^"\\]|\\.)*)"', combined)
        qf = (qm.group(1) if qm else "")[:120]
        print(f"[inspect] model={model} answer={out.get('answer')!r} question_focus={qf!r}")
    return out


@app.post("/inspect-vision", dependencies=[Depends(verify_inspect_auth)])
def inspect_vision(body: InspectVisionRequest) -> Dict[str, Any]:
    api_key = os.environ.get("ANTHROPIC_API_KEY", "").strip()
    if not api_key:
        raise HTTPException(status_code=500, detail="ANTHROPIC_API_KEY missing")

    raw_b64 = (body.screenshotBase64 or "").strip()
    if len(raw_b64) < 64:
        raise HTTPException(status_code=400, detail="screenshotBase64 too small")

    model = os.environ.get("ANTHROPIC_VISION_MODEL", "").strip()
    if not model:
        model = os.environ.get("ANTHROPIC_MODEL", "claude-haiku-4-5").strip()

    lines = body.visibleTexts or []
    numbered = "\n".join(f"{i + 1:3d}. {line}" for i, line in enumerate(lines))
    step = body.step if body.step is not None else 0

    user_text = (
        f"Form step hint (may be inaccurate): {step}\n\n"
        "NUMBERED visibleTexts lines from Android accessibility (order not guaranteed):\n"
        f"{numbered}\n\n"
        "Use the screenshot as the primary source of truth for layout and labels. "
        "Pick the safest next action for this inspection profile."
    )

    user_content: List[Dict[str, Any]] = [
        {
            "type": "image",
            "source": {
                "type": "base64",
                "media_type": "image/jpeg",
                "data": raw_b64,
            },
        },
        {"type": "text", "text": user_text},
    ]

    client = anthropic.Anthropic(api_key=api_key)
    try:
        msg = client.messages.create(
            model=model,
            max_tokens=1024,
            system=_vision_system_prompt(body.profile),
            messages=[{"role": "user", "content": user_content}],
        )
    except Exception as e:
        raise HTTPException(status_code=502, detail=str(e)) from e

    parts: List[str] = []
    for block in msg.content:
        btype = getattr(block, "type", None)
        if btype == "text":
            parts.append(getattr(block, "text", ""))
    combined = "\n".join(parts)
    out = _extract_vision_json(combined)
    if os.environ.get("INSPECT_LOG_MODEL", "").strip() in ("1", "true", "yes"):
        print(
            f"[inspect-vision] model={model} action={out.get('action')!r} "
            f"conf={out.get('confidence')!r} reason={(out.get('reason') or '')[:120]!r}"
        )
    return out
