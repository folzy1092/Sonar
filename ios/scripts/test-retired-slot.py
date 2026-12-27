#!/usr/bin/env python3
"""Exercise the actual native deck's shared-player writes against two fake slots; requires swiftc.
Not a device, codec or acoustic test. Optional argument: checkout root.
"""
import os
from pathlib import Path
import subprocess
import sys
import tempfile

root = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else Path(__file__).resolve().parents[2]
src = (root / 'ios/Sonar/Playback/BlendPlayerDeck.swift').read_text()

def decl(needle):
    start = src.index(needle)
    end = src.index('{', start) + 1
    depth = 1
    while depth:
        depth += (src[end] == '{') - (src[end] == '}')
        end += 1
    return src[start:end]

code = """
import Foundation
final class Item { var cancels = 0; func cancelPendingSeeks() { cancels += 1 } }
final class Player {
    var currentItem: Item?, defaultRate: Float = 1, rate: Float = 1, volume: Float = 1
    var prerollCancels = 0
    func playImmediately(atRate r: Float) { rate = r }
    func pause() { rate = 0 }
    func cancelPendingPrerolls() { prerollCancels += 1 }
}
final class DSP { func setSpeed(_ v:Double){}; func start(_ p:Int?, echoDelaySec:Double){} }
struct Automation { mutating func start(_ p:Int?) {} }
struct Gate { mutating func reset() {} }
final class Deck {
    let player:Player, item:Item, hls:Bool, dsp=DSP()
    var dipped=true, seekToken=0, stepper:Task<Void,Never>?, automation=Automation(), renderGate=Gate()
    var baseGain=1.0, hlsGain=1.0
    var mayPlay: () -> Bool = { true }
    init(_ p:Player,_ i:Item,_ h:Bool) { player=p; item=i; hls=h }
"""
if 'private var ownsCurrentItem:' in src:
    code += decl('private var ownsCurrentItem:') + '\n'
for member in ('var rate: Double {', 'func play()', 'func pause()', 'func stop(cancelPendingPositioning:'):
    code += decl(member) + '\n'
code += """
}
let slots=[Player(),Player()]
var errors=0
for i in 0..<30 {
    let p=slots[i % 2], old=Item(), fresh=Item()
    p.currentItem=old; let stale=Deck(p,old,true)
    p.currentItem=fresh; p.rate=1; p.defaultRate=1; p.volume=0.37
    let before=p.prerollCancels
    stale.rate=0.71; stale.pause(); stale.stop(cancelPendingPositioning:true)
    if p.rate != 1 || p.defaultRate != 1 || p.volume != 0.37 || p.prerollCancels != before || old.cancels != 1 { errors+=1 }
    p.rate=0; stale.play()
    if p.rate != 0 { errors+=1 } // user's pause on the new item wins
    let owner=Deck(p,fresh,true); owner.rate=0.91
    owner.mayPlay = { false }; owner.play()
    if p.rate != 0 { errors+=1 }
    owner.mayPlay = { true }; owner.play()
    if p.rate != 0.91 { errors+=1 }
    owner.pause(); owner.stop(cancelPendingPositioning:true)
    if p.rate != 0 || p.defaultRate != 0.91 || p.volume != 1 || p.prerollCancels != before+1 { errors+=1 }
}
print("30 alternating slot reuses / stale rate, pause, release, play + positive owner controls: \\(errors) failed assertions")
exit(errors == 0 ? 0 : 1)
"""
with tempfile.TemporaryDirectory() as d:
    p = Path(d)
    source = p / 'main.swift'
    source.write_text(code)
    subprocess.run([os.environ.get('SWIFTC', 'swiftc'), str(source), '-o', str(p/'test')], check=True)
    subprocess.run([str(p/'test')], check=True, timeout=20)
