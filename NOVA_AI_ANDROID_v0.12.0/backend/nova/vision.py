"""One-shot, user-consented screenshot analysis. Images are not written to disk."""
import base64
import binascii

import httpx

from .config import settings

MAX_IMAGE_BYTES = 2_000_000
MAX_BASE64_CHARS = ((MAX_IMAGE_BYTES + 2) // 3) * 4 + 8


def decode_screenshot(image_base64: str) -> tuple[bytes, str]:
    if not isinstance(image_base64, str) or not image_base64:
        raise ValueError("لم تصل صورة للشاشة.")
    if len(image_base64) > MAX_BASE64_CHARS:
        raise OverflowError("حجم لقطة الشاشة يتجاوز الحد المسموح (2 MB).")
    try:
        raw = base64.b64decode(image_base64, validate=True)
    except (binascii.Error, ValueError):
        raise ValueError("صيغة بيانات الصورة غير صحيحة.")
    if not raw or len(raw) > MAX_IMAGE_BYTES:
        raise OverflowError("حجم لقطة الشاشة غير صالح أو يتجاوز 2 MB.")

    if raw.startswith(b"\xff\xd8\xff") and raw.endswith(b"\xff\xd9"):
        mime = "image/jpeg"
    elif raw.startswith(b"\x89PNG\r\n\x1a\n"):
        mime = "image/png"
    elif len(raw) >= 12 and raw[:4] == b"RIFF" and raw[8:12] == b"WEBP":
        mime = "image/webp"
    else:
        raise ValueError("الصورة يجب أن تكون JPEG أو PNG أو WebP.")
    return raw, mime


async def _ask_vision_model(image_b64: str, mime: str, question: str) -> str:
    if not settings.model_api_key or not settings.model_name:
        raise RuntimeError("أكمل إعداد MODEL_API_KEY وMODEL_NAME على الخادم أولًا.")
    model = settings.vision_model_name or settings.model_name
    prompt = (
        "Analyze this user-submitted Android screenshot. Describe only what is visibly present, "
        "separate observations from guesses, and answer in Arabic. Do not attempt to extract, "
        "repeat, or infer passwords, authentication codes, payment details, or other secrets. "
        "If sensitive information is visible, tell the user to hide it before sharing another image. "
        "The screenshot is provided for this one request only and must not be stored.\n\n"
        f"User question: {question.strip()[:1500]}"
    )
    data_url = f"data:{mime};base64,{image_b64}"
    payload = {
        "model": model,
        "messages": [{
            "role": "user",
            "content": [
                {"type": "text", "text": prompt},
                {"type": "image_url", "image_url": {"url": data_url, "detail": "low"}},
            ],
        }],
        "temperature": 0.2,
    }
    headers = {
        "Authorization": f"Bearer {settings.model_api_key}",
        "Content-Type": "application/json",
    }
    async with httpx.AsyncClient(timeout=httpx.Timeout(90, connect=15)) as client:
        response = await client.post(f"{settings.model_base_url}/chat/completions", headers=headers, json=payload)
        if response.status_code >= 400:
            # Avoid echoing provider payloads that may contain request metadata.
            raise RuntimeError(f"مزود النموذج رفض تحليل الصورة (HTTP {response.status_code}). تأكد أن النموذج يدعم الصور.")
        data = response.json()
    choices = data.get("choices") or []
    if not choices:
        raise RuntimeError("لم يرجع مزود النموذج نتيجة لتحليل الصورة.")
    content = (choices[0].get("message") or {}).get("content")
    if isinstance(content, str):
        answer = content.strip()
    elif isinstance(content, list):
        answer = "\n".join(str(part.get("text", "")) for part in content if isinstance(part, dict)).strip()
    else:
        answer = ""
    if not answer:
        raise RuntimeError("رجع النموذج نتيجة فارغة لتحليل الصورة.")
    return answer[:12000]


async def analyze_screenshot(image_base64: str, question: str) -> str:
    _, mime = decode_screenshot(image_base64)
    # Provider request is the only lifetime of the image; nothing is persisted locally here.
    return await _ask_vision_model(image_base64, mime, question)
