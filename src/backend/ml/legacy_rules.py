"""Line-for-line port of the pre-ML LocalFallbackEngine.evaluateOfflineContext score.
Only used as the fit target for the day-one default weights (fit_defaults.py)."""

from .features import FeatureInput, flow_fires


def _z(value, metric, inp):
    mean, std, count = inp.baselines.get(metric, (0.0, 0.0, 0))
    if count < 5 or std <= 1e-4:
        return 0.0
    return (value - mean) / std


def _has_base(metric, inp):
    return inp.baselines.get(metric, (0, 0, 0))[2] >= 5


def legacy_score(inp: FeatureInput, spec=None) -> int:
    s = 30.0
    sw, n, cad, sec = inp.app_switches, inp.notifications, inp.typing_cadence_ms, inp.screen_on_sec
    if _has_base("metric_app_switches", inp):
        z = _z(sw, "metric_app_switches", inp)
        if z > 1.0:
            s += min((z - 1.0) * 15.0, 30.0)
    elif sw > 6:
        s += min((sw - 6) * 2.5, 25.0)
    if _has_base("metric_notifications", inp):
        z = _z(n, "metric_notifications", inp)
        if z > 1.0:
            s += min((z - 1.0) * 12.0, 25.0)
    elif n > 4:
        s += min((n - 4) * 2.0, 20.0)
    if cad > 0:
        if _has_base("metric_typing_cadence", inp):
            z = _z(cad, "metric_typing_cadence", inp)
            if z < -1.5:
                s += 10.0
            elif z > 2.0:
                s += 8.0
        elif 10 <= cad <= 180:
            s += 10.0
        elif cad > 600:
            s += 6.0
    if sec > 5400:
        s += min(((sec - 5400) / 1800) * 4.0, 12.0)
    if flow_fires(inp, spec or _SPEC()):
        s = min(s * 0.45, 40.0)
    return int(max(0.0, min(100.0, s)))


def _SPEC():
    from .spec import load_spec

    return load_spec()
