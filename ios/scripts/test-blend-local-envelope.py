#!/usr/bin/env python3
"""E05/E06. Локальная очередь анализа, карты с диска и верхняя полоса настоящего DSP, без аудиовыхода."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import sys

ios = Path(__file__).resolve().parents[1]
src = (Path(sys.argv[1]) if len(sys.argv) > 1 else ios) / 'Sonar'
blend = src / 'Core/Blend'
with tempfile.TemporaryDirectory(prefix='sonar-local-curve-') as temp:
    root = Path(temp)
    files = root / 'Sources/Sonar'
    tests = root / 'Tests/SonarTests'
    files.mkdir(parents=True)
    tests.mkdir(parents=True)
    (root / 'Package.swift').write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "LocalCurveHost", platforms: [.macOS(.v15)],
    targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
""")
    for name in ('BlendAnalysis BlendAnalyzeQueue BlendCamelot BlendCurves+Kinds BlendCurves BlendDeckAutomation '
                 'BlendFixedTempo BlendLoudness BlendPlanner+Score BlendPlanner BlendTempo BlendTimeline '
                 'BlendTailAnalysis BlendFFT BlendFeatures BlendGroove BlendPulse BlendKey BlendSections BlendSettings').split():
        shutil.copy(blend / f'{name}.swift', files)
    for name in ('SoundFX PlayerDSP BlendDeckDSP').split():
        shutil.copy(src / 'Playback' / f'{name}.swift', files)
    shutil.copy(src / 'Core/Models/JSONValue.swift', files)
    analysis = (src / 'Playback/BlendAnalysisStore.swift').read_text()
    start = analysis.index('enum BlendAnalysisFiles {')
    (files / 'Files.swift').write_text('import Foundation\n' + analysis[start:analysis.index('\n}', start)] + '\n}\n')
    for name in ('BlendFixtures', 'BlendAnalyzeQueueTests', 'BlendPlannerTests'):
        shutil.copy(src.parent / 'SonarTests' / f'{name}.swift', tests)
    shutil.copy(ios / 'SonarTests/BlendLocalEnvelopeTests.swift', tests)
    subprocess.run(['swift', 'test', '--disable-automatic-resolution', '--jobs', '1'], cwd=root, check=True)
