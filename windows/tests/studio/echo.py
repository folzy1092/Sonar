"""E04. Настоящие узлы Web Audio, прерывание до первого повтора и повторное использование дека."""
import os
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page()
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith(base + '/') else r.abort())
    page.route(base + '/echo-fixture', lambda r: r.fulfill(content_type='text/html', body='<title>Sonar</title>'))
    page.goto(base + '/echo-fixture')
    for rate in (44100, 48000):
        values = page.evaluate("""async rate => {
          const {DeckChain} = await import('/src/player/blend/deck-chain.ts')
          const {rampDeck} = await import('/src/player/blend/automation.ts')
          const {restValues} = await import('/src/player/blend/curves.ts')
          const ctx = new OfflineAudioContext(2, Math.floor(rate * .4), rate)
          const chain = new DeckChain(ctx)
          chain.output.connect(ctx.destination)
          const source = ctx.createBufferSource()
          source.buffer = ctx.createBuffer(2, rate, rate)
          source.buffer.getChannelData(0)[0] = .8
          source.buffer.getChannelData(1)[Math.floor(.19 * rate)] = .5
          source.connect(chain.gain)
          const arm = () => {
            if (chain.prepareEcho) chain.prepareEcho(.1,ctx.currentTime)
            else chain.delay.delayTime.value = .1
            chain.echoSend.gain.setValueAtTime(1,ctx.currentTime)
            chain.feedback.gain.setValueAtTime(.55,ctx.currentTime)
          }
          arm()
          source.start()
          const suspended = ctx.suspend(.02)
          const again = ctx.suspend(.065)
          const rendered = ctx.startRendering()
          await suspended
          rampDeck(chain,restValues(rate/2),ctx.currentTime,.025)
          await ctx.resume()
          await again
          arm()
          await ctx.resume()
          const buf = await rendered
          const peak = (ch,a,b)=>Math.max(...buf.getChannelData(ch).slice(Math.floor(rate*a),Math.floor(rate*b)).map(Math.abs))
          return [peak(0,0,.01),peak(0,.09,.13),peak(1,.18,.21),peak(1,.28,.32)]
        }""", rate)
        print(rate, values)
        assert values[0] > .6 and values[1] < .001 and min(values[2:]) > .4
    browser.close()
