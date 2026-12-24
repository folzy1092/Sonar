#!/usr/bin/env python3
"""Exercise the actual tap process callback and TapContext on controlled Apple API boundary doubles.
No AVFoundation, device, timing or physical-audio claims. Only the source and decoder ABI are simulated.
"""
from pathlib import Path
import subprocess, tempfile
p = Path(__file__).resolve().parents[1] / 'Sonar/Playback'
a = (p/'AudioTap.swift').read_text()
d = (p/'BlendDeckDSP.swift').read_text()
body = a.split('process: { tap, frames, _, buffers, framesOut, flagsOut in', 1)[1].split('\n            }\n        )', 1)[0]
support = r"""
import Foundation
typealias OSStatus=Int32
typealias CMItemCount=Int
typealias AudioFormatID=UInt32
typealias AudioFormatFlags=UInt32
let noErr:Int32=0, kAudioFormatLinearPCM:UInt32=1, kAudioFormatFlagIsFloat:UInt32=1
let kAudioFormatFlagIsNonInterleaved:UInt32=32, kAudioFormatFlagIsBigEndian:UInt32=2
struct AudioStreamBasicDescription {var mFormatID:UInt32=1,mFormatFlags:UInt32=1,mBitsPerChannel:UInt32=32,mChannelsPerFrame:UInt32=2,mBytesPerFrame:UInt32=8;var mSampleRate=48000.0}
struct CMTime {let seconds:Double;var isValid:Bool{seconds.isFinite};var isNumeric:Bool{seconds.isFinite}}
struct CMTimeRange {var start=CMTime(seconds:0),duration=CMTime(seconds:1);static let invalid=Self(start:.init(seconds:.nan))}
func mach_absolute_time()->UInt64 { DispatchTime.now().uptimeNanoseconds }
struct Buffer {var mNumberChannels:UInt32,mDataByteSize:UInt32,mData:UnsafeMutableRawPointer?}
typealias AudioBufferList=[Buffer]
extension Array where Element==Buffer {init(_ p:UnsafeMutablePointer<AudioBufferList>){self=p.pointee}}
typealias UnsafeMutableAudioBufferListPointer=AudioBufferList
final class OSAllocatedUnfairLock<T>:@unchecked Sendable {
    var value:T;init(initialState:T){value=initialState}
    func withLock<R>(_ f:(inout T)->R)->R{f(&value)}
    func withLockIfAvailable<R>(_ f:(inout T)->R)->R?{f(&value)}
}
struct HeadphoneProfile:Sendable,Equatable{}
enum HeadphoneEQ{
    static let maxFilters=1
    static func biquads(_ p:HeadphoneProfile,sampleRate:Double)->[Biquad]{[]}
    static func preampGain(_ p:HeadphoneProfile)->Double{1}
}
struct BlendPCMFlightTiming{let entered,sourceReady:UInt64;let requested:Int;let flags:UInt32}
struct Flight {func enter(_ t:UInt64){};func finish(_ t:UInt64){};func sourceReturned(_ t:UInt64){}}
struct BlendPCMObservation{static func signal(_ f:Float)->Bool{abs(f)>0.0001}}
final class BlendDeckDSP{
    let flight=Flight();var beginCount=0;var good=0,bad=0;var lastMedia:Double?
    func prepare(sampleRate:Double,channels:Int,maxFrames:Int){};func unprepare(){}
    func begin(startMs:Double?,durationMs:Double,frames:Int)->Bool{beginCount+=1;return true}
    func process(_ x:Float,channel:Int,frame:Int)->Float{x*0.5}
    func noteInvalidBlock(){bad+=1}
    func noteBlock(frames:Int,at:UInt64,inputSignal:Bool?,outputSignal:Bool?,inputPeak:Float?,outputPeak:Float?,effectsMask:Int?,mediaStartMs:Double?){good+=1;lastMedia=mediaStartMs}
    func recordFlight(_ c:BlendPCMFlightTiming,ended:UInt64,frames:Int,rate:Double,mask:Int,error:OSStatus=0,mediaMs:Double?=nil,input:Float?=nil,output:Float?=nil){}
}
struct Tap{let info:UnsafeMutableRawPointer, status:OSStatus, provided:Int, flags:UInt32}
func MTAudioProcessingTapGetStorage(_ t:Tap)->UnsafeMutableRawPointer{t.info}
func MTAudioProcessingTapGetSourceAudio(_ t:Tap,_ n:Int,_ b:UnsafeMutablePointer<AudioBufferList>,_ flags:UnsafeMutablePointer<UInt32>,_ r:inout CMTimeRange,_ out:UnsafeMutablePointer<Int>)->OSStatus{
    if t.status==0 {out.pointee=t.provided;flags.pointee=t.flags;r = .init(start:.init(seconds:1.75))}
    return t.status
}
"""
main = r"""
var errors=0
func check(_ label:String,_ ok:Bool){print(ok ? "PASS":"FAIL",label);if !ok{errors+=1}}
let dsp=BlendDeckDSP(), params=AudioTapParams()
let ctx=TapContext(params:params,leveler:false,blend:dsp)
var format=AudioStreamBasicDescription()
ctx.prepare(format:format,maxFrames:8)
var out=31,flags:UInt32=0xff,list:AudioBufferList=[]
func call(_ status:OSStatus, _ provided:Int, _ sourceFlags:UInt32){
    let t=Tap(info:Unmanaged.passUnretained(ctx).toOpaque(),status:status,provided:provided,flags:sourceFlags)
    callback(t,8,&list,&out,&flags)
}
call(-33,0,0)
check("source error may leave out params dirty: advertise zero frames and no spurious EOS",out==0 && flags==0 && dsp.good==0 && dsp.bad==1)
var samples=[Float](repeating:0.4,count:16)
samples.withUnsafeMutableBufferPointer{ b in
    list=[Buffer(mNumberChannels:2,mDataByteSize:32,mData:b.baseAddress)]
    call(0,8,0)
    check("truncated successful read cannot expose eight frames to sink",out==0 && dsp.good==0 && dsp.bad==2)
    check("invalid geometry must not partially process samples or advance the timeline",b[0]==0.4 && dsp.beginCount==0)
    for i in b.indices {b[i]=0.4}
    call(0,4,0x200)
    check("valid short final read: exact count, source flags, PTS and both channels",out==4 && flags==0x200 && dsp.good==1 && dsp.lastMedia==1750 && b[0]==0.2 && b[7]==0.2 && b[8]==0.4)
    call(0,0,0x200)
    check("successful empty final buffer preserves EOS",out==0 && flags==0x200)
    format.mFormatFlags |= kAudioFormatFlagIsNonInterleaved; format.mBytesPerFrame=4
    ctx.prepare(format:format,maxFrames:8)
    for i in b.indices {b[i]=i<8 ? 0.6 : -0.5}
    call(0,4,0)
    check("buffer channel layout inconsistent with prepared format cannot be rendered",out==0 && dsp.good==1 && b[0]==0.6)
    list=[Buffer(mNumberChannels:1,mDataByteSize:32,mData:b.baseAddress),
          Buffer(mNumberChannels:1,mDataByteSize:32,mData:b.baseAddress!.advanced(by:8))]
    let beforePlanar=dsp.good
    call(0,4,0x100)
    check("two proper planes preserve stereo polarity, source flags and unused tail",out==4 && flags==0x100 && dsp.good==beforePlanar+1 && b[0]==0.3 && b[8]==(-0.25) && b[4]==0.6)
    format=AudioStreamBasicDescription();list=[Buffer(mNumberChannels:2,mDataByteSize:32,mData:b.baseAddress)]
    format.mFormatFlags |= kAudioFormatFlagIsBigEndian
    ctx.prepare(format:format,maxFrames:8)
    for i in b.indices {b[i]=0.4}
    let beforeForeign=dsp.good
    call(0,4,0)
    check("unsupported byte order passes through without interpreting foreign float bits",out==4 && b[0]==0.4 && dsp.good==beforeForeign)
    format.mFormatFlags=kAudioFormatFlagIsFloat;format.mBytesPerFrame=16
    for i in b.indices {b[i]=0.4}
    let beforePadded=dsp.good
    ctx.prepare(format:format,maxFrames:8);call(0,4,0)
    check("padded float PCM is not interpreted as tightly packed",out==4 && b[1]==0.4 && dsp.good==beforePadded)
}
exit(errors==0 ? 0:1)
"""
with tempfile.TemporaryDirectory(prefix='sonar-tap-contract-') as temp:
    t=Path(temp); code=t/'main.swift'
    code.write_text(support+d[d.index('struct BlendPCMLayout {'):d.index('struct BlendPCMObservation:')]
                    +a[a.index('final class AudioTapParams:'):] + '\nfunc callback(_ tap:Tap,_ frames:Int,_ buffers:UnsafeMutablePointer<AudioBufferList>,_ framesOut:UnsafeMutablePointer<Int>,_ flagsOut:UnsafeMutablePointer<UInt32>){'
                    +body+'\n}\n'+main)
    subprocess.run(['swiftc','-swift-version','5','-module-cache-path',str(t/'modules'),str(code),*[str(p/f) for f in ('PlayerDSP.swift','SoundFX.swift','Space.swift')],'-o',str(t/'tap')],check=True)
    raise SystemExit(subprocess.run([str(t/'tap')],timeout=20).returncode)
