"""Bind the public workbench to the checked-in synthetic benchmark report."""
import json
from .checks import HostedChecks
from .server import BUNDLED_REPORT, handler
from .telemetry import RedisTelemetry

PublicWorkbenchHandler = handler(json.loads(BUNDLED_REPORT.read_text(encoding="utf-8")), database=None,
                                 remote=RedisTelemetry.from_environment(),
                                 checks=HostedChecks.from_environment())
