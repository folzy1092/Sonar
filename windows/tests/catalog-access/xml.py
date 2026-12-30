"""Real client XML picker to matcher, fixture-only. Never fetch media or open local files from the XML."""
import hashlib, json, os
from playwright.sync_api import sync_playwright,expect
base=os.environ.get("SONAR_FIXTURE","http://127.0.0.1:5328").rstrip("/")
track='<key>4</key><dict><key>Track ID</key><integer>4</integer><key>Persistent ID</key><string>abcdef0123456789</string><key>Name</key><string>Title</string><key>Artist</key><string>Artist</string><key>Total Time</key><integer>100</integer><key>Location</key><string>file:///private/hidden</string></dict>'
def playlist(title,ids):
    return '<dict><key>Name</key><string>'+title+'</string><key>Playlist Items</key><array>'+''.join('<dict><key>Track ID</key><integer>'+str(i)+'</integer></dict>' for i in ids)+'</array></dict>'
def doc(tracks,lists):
    return '<?xml version="1.0" encoding="UTF-8"?><!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd"><plist version="1.0"><dict><key>Tracks</key><dict>'+tracks+'</dict><key>Playlists</key><array>'+lists+'</array></dict></plist>'
system='<dict><key>Master</key><true/><key>Name</key><string>Library</string><key>Playlist Items</key><array><dict><key>Track ID</key><integer>4</integer></dict></array></dict>'
folder='<dict><key>Folder</key><true/><key>Name</key><string>Folder</string></dict>'
xml=doc(track,system+folder+playlist('Empty',[])+playlist('Ordered',[4,999,4]))
ref='catalog:apple-file:ABCDEF0123456789'
fields=['Ordered',ref,'Title','Artist','100','','','','null',ref,'Title','Artist','100']
key='local-import:apple-xml:'+hashlib.sha256(('\x00'.join(fields)+'\x00').encode()).hexdigest()
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM","/usr/bin/chromium"),args=['--disable-gpu','--no-proxy-server'])
    page=browser.new_page(locale='en-US')
    remote=[];errors=[]
    page.route("https://**",lambda r:(remote.append(r.request.url),r.abort()))
    page.on('pageerror',lambda e:errors.append(str(e)))
    page.goto(base+'/tests/catalog-access/xml.html')
    picker=page.locator('input[type=file]')
    def choose(content):
        picker.set_input_files(dict(name='secret-desktop-name.xml',mimeType='application/xml',buffer=content.encode()))
    choose(xml)
    confirm=page.get_by_role('button',name='Find matches');expect(confirm).to_be_visible(timeout=45000)
    assert page.evaluate('window.calls')==[]
    assert page.get_by_text('Ordered',exact=True).is_visible()
    confirm.click()
    page.wait_for_function("window.calls.some(([k])=>k==='match')")
    result=page.evaluate('''() => ({head:fixture.importJob.state.head,tracks:fixture.importJob.state.tracks,events:window.calls})''')
    assert page.evaluate('fixture.importJob.keepRepeats')
    page.evaluate('fixture.importJob.toggleRepeats()'); assert not page.evaluate('fixture.importJob.keepRepeats')
    assert result['head']['source']==key and result['head']['total']==3 and result['head']['partial']
    assert [t['ref'] for t in result['tracks']]==[ref,ref]
    native=json.dumps(result['events'])
    assert 'file:///' not in native and 'secret-desktop-name' not in native and '<plist' not in native
    assert [e[0] for e in result['events']].count('match')==1
    choose(doc(track,playlist('First',[4])+playlist('Second',[4])))
    expect(page.get_by_text('First',exact=True)).to_be_visible()
    # Pure parser runs inside same WebView browser. No external entity/DTD, invalid XML, duplicates, oversize.
    rejects=[xml.replace('http://www.apple.com/DTDs/PropertyList-1.0.dtd','https://bogus.invalid/x'),
        xml.replace('<plist version="1.0">','<!ENTITY x SYSTEM "file:///private/hidden"><plist>'),
        doc(track,system+folder),doc(track,playlist('P',[4])*101),doc(track+track,playlist('P',[4])),doc(track,playlist('P',[4]*2001)),
        xml.replace('<dict>','<dict onload="bad">',1),xml.replace('<key>Tracks</key>', '<key>Nested</key>'+'<array>'*33+'<string>x</string>'+'</array>'*33+'<key>Tracks</key>'), '<plist>'+('x'*(2*1024*1024))+'</plist>']
    for invalid in rejects:
        assert page.evaluate('''s=>{try{fixture.xml.parseApplePlaylistXml(new TextEncoder().encode(s));return false}catch{return true}}''',invalid)
    assert not errors,errors
    assert not remote,remote
    browser.close();print('XML picker: order/repeats/gap + shared SHA, paths and filenames excluded, consent before matching, multi-list picker, nine rejected inputs. No external traffic.')
