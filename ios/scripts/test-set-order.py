#!/usr/bin/env python3
"""G04. Офлайн-сверка настоящих SetBuilder в Swift 6 и Node.js 22.13+.
Одинаковые наборы для обеих платформ. Сравниваем жадный выбор, прежний просмотр на два шага
и ранжирование обеих полных цепочек. Входные файлы и настройки приложения не читаются.
"""
import json
from pathlib import Path
import random
import statistics
import subprocess
import tempfile

root = Path(__file__).resolve().parents[2]
sw = root / "ios/Sonar/Core/Blend"
ts = root / "windows/src/player/blend"
curves = ["flat", "rise", "wave", "fall"]


def corpus():
    fixture = json.loads((ts / "set-builder.fixture.json").read_text())
    rows = [fixture["input"], [], fixture["input"][:1], list(reversed(fixture["input"]))]
    rng = random.Random(71100128)
    for n in (6, 12, 30, 60, 100):
        for series in range(8):
            tracks = []
            for i in range(n):
                bpm = rng.choice([64, 71, 85, 90, 100, 120, 124, 128, 142, 150, 160, 170])
                if series % 2:
                    bpm += rng.randint(-16, 16) / 10
                if series == 2:
                    bpm = 128
                track = dict(ref="sc:" + str(i), bpm=bpm, key=rng.randrange(24),
                             loudness=-rng.randrange(60, 210) / 10)
                if series == 3 and i % 3 == 0:
                    track["key"] = None
                if series == 4 and i % 3 == 0:
                    track.update(bpm=None, loudness=None, key=None)
                if series == 5 and i % 3 == 1:
                    track["ref"] = tracks[-1]["ref"]
                if series == 6:
                    track.update(loudness=-10, key=0, bpm=128)
                tracks.append(track)
            rows.append(tracks)
    return rows, fixture


def build(folder):
    source = (sw / "SetBuilder.swift").read_text()
    party = (sw / "BlendPartyOrder.swift").read_text().split("final class PartyOrder")[0]
    (folder / "Cases.swift").write_text(party + "\n" + source + r"""
extension SetBuilder {
    static func costs(_ input: [SetInput], _ result: SetResult, _ curve: SetCurve) -> [Double] {
        let source = Dictionary(input.map { ($0.ref, $0) }, uniquingKeysWith: { first, _ in first })
        let items = result.rows.filter(\.analyzed).enumerated().map { i, row -> Item in
            let x = source[row.ref]!
            return Item(ref: row.ref, index: i, bpm: x.bpm!, key: x.key,
                        energy: BlendParty.trackEnergy(loudness: x.loudness!, bpm: x.bpm!))
        }
        guard items.count > 1 else { return [] }
        let values = items.map(\.energy)
        let mean = values.reduce(0, +) / Double(values.count)
        let lo = values.min()!, hi = values.max()!
        return (1..<items.count).map { i in
            let target = curveTarget(curve, i, items.count, lo: lo, hi: hi, mean: mean)
            return stepCost(items[i - 1], items[i], target)
        }
    }
}

struct Result: Encodable {
    let curve: String
    let order: [String]
    let jumps: [Bool]
    let analyzed: Int
    let worst, total, micros: Double
    init(_ input: [SetInput], _ c: SetCurve, _ ranking: SetBuilder.Ranking, refs: [String: String] = [:]) {
        let t = DispatchTime.now().uptimeNanoseconds
        let result = SetBuilder.build(input, curve: c, ranking: ranking, originals: refs)
        micros = Double(DispatchTime.now().uptimeNanoseconds - t) / 1000
        let costs = SetBuilder.costs(input, result, c)
        worst = costs.max() ?? 0
        total = costs.reduce(0, +)
        curve = c.rawValue
        order = result.rows.map(\.ref)
        jumps = result.rows.map(\.jump)
        analyzed = result.analyzed
    }
}

struct Example: Decodable {
    let curve: String
    let input: [SetInput]
    let pins: Set<Int>
}

@main struct Runner {
    static func main() throws {
        let data = FileHandle.standardInput.readDataToEndOfFile()
        if CommandLine.arguments.contains("--shared") {
            let examples = try JSONDecoder().decode([Example].self, from: data)
            let orders = examples.map {
                SetSlots.order($0.input, slots: Array($0.input.indices), pins: $0.pins,
                               curve: SetCurve(rawValue: $0.curve)!, rebuild: false)
            }
            FileHandle.standardOutput.write(try JSONEncoder().encode(orders))
            return
        }
        let sets = try JSONDecoder().decode([[SetInput]].self, from: data)
        var output = [[Result]]()
        for input in sets {
            if CommandLine.arguments.contains("--occurrences") {
                let slots = input.enumerated().map {
                    SetInput(ref: String($0.offset), bpm: $0.element.bpm, key: $0.element.key, loudness: $0.element.loudness)
                }
                let refs = Dictionary(uniqueKeysWithValues: zip(slots.map(\.ref), input.map(\.ref)))
                for c in SetCurve.allCases {
                    output.append([Result(slots, c, .greedy), Result(slots, c, .chain), Result(slots, c, .chain, refs: refs)])
                }
                continue
            }
            for curve in SetCurve.allCases {
                output.append([Result(input, curve, .greedy), Result(input, curve, .twoStep), Result(input, curve, .chain)])
            }
        }
        FileHandle.standardOutput.write(try JSONEncoder().encode(output))
    }
}
""")
    subprocess.run(["swiftc", "-swift-version", "6", "-O", "-whole-module-optimization", "-num-threads", "1",
                    *[sw / (name + ".swift") for name in ("BlendAnalysis", "BlendFFT", "BlendCamelot", "SetSlots")],
                    folder / "Cases.swift", "-o", folder / "cases"], check=True)
    # Node убирает типы TS сам. Расширения нужны для его загрузчика модулей.
    for name in ("set-builder", "camelot", "party-core"):
        code = (ts / (name + ".ts")).read_text()
        for module in ("camelot", "party-core"):
            code = code.replace("from './" + module + "'", "from './" + module + ".mts'")
        (folder / (name + ".mts")).write_text(code)
    (folder / "compare.mjs").write_text("""
import { readFileSync } from 'node:fs'
import { buildSet, SET_CURVES } from './set-builder.mts'
const cases = JSON.parse(readFileSync(0, 'utf8'))
const results = cases.flatMap(input => SET_CURVES.map(curve => ['greedy', 'twoStep', 'chain'].map(mode => {
  const { rows, analyzed } = buildSet(input, curve, mode)
  return {curve, order:rows.map(x => x.ref), jumps:rows.map(x => x.jump), analyzed}
})))
process.stdout.write(JSON.stringify(results))
""")


def report(rows, left, right, expected):
    assert len(left) == len(right) == len(rows) * len(curves)
    for i, (variants, pc) in enumerate(zip(left, right)):
        for mode, (result, mirror) in enumerate(zip(variants, pc)):
            for field, value in mirror.items():
                if result[field] != value:
                    raise AssertionError((i, mode, field, result[field], value))
            assert len(result["order"]) == len(set(t["ref"] for t in rows[i // len(curves)]))
            assert len(result["order"]) == len(set(result["order"]))
            assert result["order"][:1] == variants[1]["order"][:1]
            assert result["order"][result["analyzed"]:] == variants[1]["order"][result["analyzed"]:]
        if i < len(curves):
            for idx, key in ((1, "expected"), (2, "chain")):
                want = expected[key][pc[idx]["curve"]]
                assert pc[idx]["order"] == want["order"] and sum(pc[idx]["jumps"]) == want["jumps"]
        old, new = variants[1:]
        assert new["worst"] <= old["worst"] + 1e-8 and new["total"] <= old["total"] + 1e-8
        assert sum(new["jumps"]) <= sum(old["jumps"])
    print("Swift и TS совпали, наборов с четырьмя кривыми:", len(left))
    varying = [r for r in left if r[0]["analyzed"] > 1]
    for idx, label in enumerate(["жадный", "два шага", "цепочка"]):
        subset = [r[idx] for r in varying]
        times = sorted(r["micros"] for r in subset if len(r["order"]) == 100)
        print(label, "среднее худшего %.4f" % statistics.mean(r["worst"] for r in subset),
              "максимум %.4f" % max(r["worst"] for r in subset),
              "сумма цен %.3f" % sum(r["total"] for r in subset),
              "скачков", sum(sum(r["jumps"]) for r in subset),
              "повторов", sum(len(r["order"]) - len(set(r["order"])) for r in subset),
              "100 треков, мкс p50/p95 %.1f/%.1f" % (statistics.median(times), times[int(0.95 * len(times))]))
    for idx, label in enumerate(["жадный", "два шага"]):
        diff = [r[2]["worst"] - r[idx]["worst"] for r in left]
        print("Против варианта", label, "лучше/хуже по худшей цене:",
              sum(d < -1e-9 for d in diff), sum(d > 1e-9 for d in diff),
              "сумма выше", sum(r[2]["total"] > r[idx]["total"] + 1e-8 for r in left),
              "скачков больше", sum(sum(r[2]["jumps"]) > sum(r[idx]["jumps"]) for r in left))
    i = max(range(len(left)), key=lambda k: left[k][1]["worst"] - left[k][0]["worst"])
    print("Проверка худшего случая на двух шагах, набор", i // len(curves), curves[i % len(curves)],
          " → ".join("%.4f" % result["worst"] for result in left[i]))


def repeated(folder):
    examples = json.loads((root / "shared/studio/set-repeats.json").read_text())
    orders = json.loads(subprocess.check_output([folder / "cases", "--shared"], input=json.dumps(examples).encode()))
    assert len(orders) == len(examples) >= 15
    for case, order in zip(examples, orders):
        assert order == case["expected"], (case["name"], order, case["expected"])
        assert sorted(order) == list(range(len(case["input"])))
        assert all(order[i] == i for i in case["pins"])
    print("Общие примеры с повторами и закреплениями:", len(orders))

    rng = random.Random(71100129)
    sets = []
    for _ in range(24):
        source = [dict(ref="sc:" + str(i), bpm=rng.randrange(85, 156), key=rng.randrange(24),
                       loudness=-rng.randrange(60, 210) / 10) for i in range(60)]
        sets.append(source + rng.choices(source, k=40))
    output = json.loads(subprocess.check_output([folder / "cases", "--occurrences"], input=json.dumps(sets).encode()))
    assert len(output) == len(sets) * len(curves)
    repeats = [0] * 3
    for i, variants in enumerate(output):
        refs = [x["ref"] for x in sets[i // len(curves)]]
        adjacent = []
        for j, result in enumerate(variants):
            assert sorted(map(int, result["order"])) == list(range(100))
            ordered = [refs[int(slot)] for slot in result["order"]]
            adjacent.append(sum(a == b for a, b in zip(ordered, ordered[1:])))
            repeats[j] += adjacent[-1]
        _, before, after = variants
        assert before["order"][0] == after["order"][0] and adjacent[2] <= adjacent[1]
        assert after["worst"] <= before["worst"] + 1e-8 and sum(after["jumps"]) <= sum(before["jumps"])
    assert repeats[2] < repeats[1]
    for idx, label in enumerate(["жадный", "до", "после"]):
        values = [row[idx] for row in output]
        times = sorted(r["micros"] for r in values)
        print(len(output), "сетов по 100 вхождений,", label, "соседних повторов", repeats[idx],
              "среднее худшего %.4f" % statistics.mean(r["worst"] for r in values),
              "скачков", sum(sum(r["jumps"]) for r in values),
              "мкс p50/p95 %.1f/%.1f" % (statistics.median(times), times[int(0.95 * len(times))]))


if __name__ == "__main__":
    rows, expected = corpus()
    with tempfile.TemporaryDirectory(prefix="sonar-order-") as tmp:
        folder = Path(tmp)
        build(folder)
        data = json.dumps(rows).encode()
        swift = json.loads(subprocess.check_output([folder / "cases"], input=data))
        pc = json.loads(subprocess.check_output(["node", "--experimental-strip-types", folder / "compare.mjs"], input=data))
        report(rows, swift, pc, expected)
        repeated(folder)
