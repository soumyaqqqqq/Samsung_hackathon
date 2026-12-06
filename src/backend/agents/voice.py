"""
FRIDAY - VoiceAgent
Transcribes audio files using whisper.cpp binary and deletes audio after transcription.
"""

import asyncio
import logging
import os
import re
import time
import uuid
from pathlib import Path

logger = logging.getLogger("friday.voice")

_BACKEND_DIR = Path(__file__).resolve().parent.parent
_WHISPER_CLI = _BACKEND_DIR / "whisper.cpp" / "build" / "bin" / "whisper-cli"
_MODEL_PATH = _BACKEND_DIR / "whisper.cpp" / "models" / "ggml-base.bin"
_AUDIO_DIR = _BACKEND_DIR / "data" / "audio"

_LIB_DIRS = ":".join([
    str(_BACKEND_DIR / "whisper.cpp" / "build" / "src"),
    str(_BACKEND_DIR / "whisper.cpp" / "build" / "ggml" / "src"),
])

_ALLOWED_FORMAT_RE = re.compile(r"^[a-z0-9]{1,8}$")


def _sanitize_format(source_format: str) -> str:
    cleaned = (source_format or "wav").strip().lower().lstrip(".")
    return cleaned if _ALLOWED_FORMAT_RE.match(cleaned) else "wav"


class VoiceAgent:
    """Transcribes audio to text using the whisper.cpp binary."""

    def __init__(
        self,
        model_path: str | None = None,
        binary_path: str | None = None,
        language: str = "en",
    ):
        self.model_path = Path(model_path) if model_path else _MODEL_PATH
        self.binary_path = Path(binary_path) if binary_path else _WHISPER_CLI
        self.language = language

        if not self.binary_path.exists():
            raise FileNotFoundError(
                f"whisper-cli binary not found at {self.binary_path}. "
                "Run 'make' inside whisper.cpp/ to build it."
            )
        if not self.model_path.exists():
            raise FileNotFoundError(
                f"Whisper model not found at {self.model_path}. "
                "Run: bash whisper.cpp/models/download-ggml-model.sh base"
            )

        _AUDIO_DIR.mkdir(parents=True, exist_ok=True)
        logger.info(
            "VoiceAgent ready: binary=%s, model=%s, lang=%s",
            self.binary_path.name,
            self.model_path.name,
            self.language,
        )

    async def transcribe_bytes(self, audio_data: bytes, source_format: str = "wav") -> dict:
        """Transcribe raw audio bytes and delete staging audio files afterwards."""
        t0 = time.time()
        file_id = uuid.uuid4().hex[:12]
        safe_fmt = _sanitize_format(source_format)

        raw_path = _AUDIO_DIR / f"{file_id}_raw.{safe_fmt}"
        wav_path = _AUDIO_DIR / f"{file_id}.wav"
        raw_path.write_bytes(audio_data)

        try:
            await self._convert_to_wav(raw_path, wav_path)
            text = await self._run_whisper(wav_path)
            duration_ms = int((time.time() - t0) * 1000)
            logger.info("Transcription complete: %d chars in %dms", len(text), duration_ms)
            return {
                "text": text,
                "duration_ms": duration_ms,
                "error": None,
            }
        except Exception as exc:
            duration_ms = int((time.time() - t0) * 1000)
            logger.error("Transcription failed after %dms: %s", duration_ms, exc)
            return {
                "text": "",
                "duration_ms": duration_ms,
                "error": str(exc),
            }
        finally:
            raw_path.unlink(missing_ok=True)
            wav_path.unlink(missing_ok=True)

    async def _convert_to_wav(self, input_path: Path, output_path: Path) -> None:
        """Convert audio to 16kHz mono WAV using ffmpeg with timeout."""
        cmd = [
            "ffmpeg",
            "-y",
            "-i",
            str(input_path),
            "-ar",
            "16000",
            "-ac",
            "1",
            "-c:a",
            "pcm_s16le",
            str(output_path),
        ]

        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        try:
            _, stderr = await asyncio.wait_for(proc.communicate(), timeout=30.0)
        except asyncio.TimeoutError:
            proc.kill()
            await proc.communicate()
            raise RuntimeError("ffmpeg conversion timed out")

        if proc.returncode != 0:
            err_msg = stderr.decode(errors="replace").strip().split("\n")[-1] if stderr else "Unknown error"
            raise RuntimeError(f"ffmpeg conversion failed: {err_msg}")

        if not output_path.exists() or output_path.stat().st_size == 0:
            raise RuntimeError("ffmpeg produced empty output")

    async def _run_whisper(self, wav_path: Path) -> str:
        """Run whisper-cli with timeout and return transcribed text."""
        cmd = [
            str(self.binary_path),
            "-m",
            str(self.model_path),
            "-f",
            str(wav_path),
            "-l",
            self.language,
            "--no-timestamps",
            "-t",
            str(min(os.cpu_count() or 4, 8)),
        ]

        env = os.environ.copy()
        existing_ld = env.get("LD_LIBRARY_PATH", "")
        env["LD_LIBRARY_PATH"] = f"{_LIB_DIRS}:{existing_ld}" if existing_ld else _LIB_DIRS

        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            env=env,
        )
        try:
            stdout, stderr = await asyncio.wait_for(proc.communicate(), timeout=60.0)
        except asyncio.TimeoutError:
            proc.kill()
            await proc.communicate()
            raise RuntimeError("whisper-cli timed out")

        if proc.returncode != 0:
            err_msg = stderr.decode(errors="replace").strip().split("\n")[-1] if stderr else "Unknown error"
            raise RuntimeError(f"whisper-cli failed (exit {proc.returncode}): {err_msg}")

        text = stdout.decode(errors="replace").strip()
        lines = [line.strip() for line in text.split("\n") if line.strip()]
        return " ".join(lines)
