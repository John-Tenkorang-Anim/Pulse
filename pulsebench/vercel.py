"""Bind the public workbench to the checked-in synthetic benchmark report."""
import json
from pathlib import Path

from .server import handler

REPORT_PATH = Path(__file__).resolve().parents[1] / "deploy" / "vercel" / "report.json"
PublicWorkbenchHandler = handler(json.loads(REPORT_PATH.read_text(encoding="utf-8")), database=None)
