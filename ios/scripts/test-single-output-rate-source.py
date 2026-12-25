#!/usr/bin/env python3
"""Structural/numeric checks only; Swift math host and native XCTest are separate gates."""
from pathlib import Path
import math

root = Path(__file__).resolve().parents[1]
curve = (root / "Sonar/Playback/SingleOutputRateTrajectory.swift").read_text()
capability = (root / "Sonar/Playback/SingleOutputTimePitchCapability.swift").read_text()
probe = (root / "SonarTests/SingleOutputTimePitchRampProbeTests.swift").read_text()
checks = {
    "rate is output-frame based": "frame - outputStart" in curve,
    "media progression integrates endpoints": "elapsed * (from + rate(at: frame)) / 2" in curve,
    "inverse handles near-constant rate": "from + discriminant.squareRoot()" in curve,
    "rate parameter identity": "parameter(withAddress: address)" in capability and "kNewTimePitchParam_Rate" in capability,
    "requires writable and rampable flag": ".flag_IsWritable" in capability and ".flag_CanRamp" in capability,
    "unsupported has no address": "status == .advertised ? address : nil" in capability,
    "unsupported native probe skips explicitly before graph setup": probe.index("throw XCTSkip") < probe.index("engine.attach"),
    "one nonzero scheduled event in realtime observer": probe.count("schedule(AUEventSampleTimeImmediate, duration, address, target)") == 1,
    "no timer or repeated property writes": probe.count("pitch.rate =") == 1 and "AVPlayer" not in probe,
    "three reported start rates": all(x in probe for x in ["verifyContinuousRamp(from: 0.935)", "verifyContinuousRamp(from: 1.083)", "verifyContinuousRamp(from: 0.962)"]),
    "actual rendered stereo and source position": "engine.renderOffline" in probe and "player.playerTime(forNodeTime:" in probe and "quiet PCM" in probe,
    "native test rejects direct step and ignored event": "abs(measuredRamp - Double(Self.ramp))" in probe and "abs(measuredRamp - Double(Self.ramp) * startingRate)" in probe,
}
assert all(checks.values()), [name for name, result in checks.items() if not result]
# Independent mathematical reference: 12 s native trial must distinguish both
# constant-rate hypotheses by more than twice the 4,096-frame clock tolerance.
for start in (0.935, 1.083, 0.962):
    duration = 12 * 48000
    expected = duration * (start + 1) / 2
    assert abs(expected - duration) > 2 * 4096
    assert abs(expected - duration * start) > 2 * 4096
    mid = duration / 2
    half = mid * (start + (start + 1) / 2) / 2
    slope = (1 - start) / duration
    inverse = 2 * half / (start + math.sqrt(start * start + 2 * slope * half))
    assert abs(inverse - mid) < 1e-9
print(f"{len(checks)}/{len(checks)} rate source checks + 3/3 independent numerical cases passed; Swift/native unrun")
