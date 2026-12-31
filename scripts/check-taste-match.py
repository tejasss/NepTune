"""Taste Match link page: mobile layout and safe launch targets; no external app is launched."""
from pathlib import Path
from playwright.sync_api import sync_playwright

root = Path(__file__).resolve().parents[1]
reports = root / 'website-reports'
reports.mkdir(exist_ok=True)
url = (root / 'site/match/index.html').as_uri()
card = 'AZ_-' * 120
with sync_playwright() as p:
    browser = p.chromium.launch()
    page = browser.new_page(user_agent='Android Chrome')
    for width in (320, 360, 480, 768):
        page.set_viewport_size({'width': width, 'height': 800})
        page.goto(url + '#' + card)
        assert page.locator('#open').is_visible()
        assert page.locator('#open').get_attribute('href') == f'intent://match/{card}#Intent;scheme=opentune;package=com.opentune;end'
        assert page.evaluate('document.documentElement.scrollWidth <= innerWidth')
        page.screenshot(path=str(reports / f'taste-match-{width}.png'))
    for fragment in ('', '#short', '#%3Cscript%3E', '#' + card + ';end'):
        page.goto(url + fragment)
        page.reload()
        assert page.locator('#open').is_hidden()
        assert 'incomplete' in page.locator('#message').inner_text()
    desktop = browser.new_page(user_agent='Desktop')
    desktop.goto(url + '#' + card)
    assert desktop.locator('#open').get_attribute('href') == f'opentune://match/{card}'

    # A short link: the card is asked for by its id alone, and unlocked in the page. The same one as in TasteLinksTest.kt.
    secret = 'k3yOfTwentyTwoLetters0'
    sealed = 'AAECAwQFBgcICQoLRgIJ980ASjArHE9fK3fTRXnwd_ftT9PU9LySLGTk76H9LdvCbe0DwHqrMiBRrOcu-VGejoHIophkTUy3OB_zoRUxr25VAOoRYJnRtOrUoXJxBKiG'
    inside = 'ATP7Y2BgYA90YHEszkhk5nAsKsksLlEwOAFjGcJZRicYWBnAgPkFlH4JpV9B6ddQ-g0A'
    asked = []
    answer = {}
    def server(route):
        asked.append(route.request.url)
        if answer.get('fail'): route.abort()
        else: route.fulfill(status=answer.get('status', 200), json=answer.get('json', {'data': sealed}), headers={'Access-Control-Allow-Origin': '*'})
    short = browser.new_page(user_agent='Android Chrome', viewport={'width': 320, 'height': 800})
    short.route('https://neptune-server-pi.vercel.app/**', server)
    def open_short(key=secret, **what):
        answer.clear(); answer.update(what); asked.clear()
        short.goto('about:blank'); short.goto(url + '#WebAndApp2' + key)
        short.wait_for_function("!document.getElementById('message').textContent.startsWith('Opening')")
        assert asked == ['https://neptune-server-pi.vercel.app/v1/links/WebAndApp2'], asked
        return short.locator('#message').inner_text(), short.locator('#open').get_attribute('href')
    said, href = open_short()
    assert href == f'intent://match/{inside}#Intent;scheme=opentune;package=com.opentune;end', href
    assert 'A friend wants to know' in said and 'only this link unlocks it' in short.locator('#help').inner_text()
    assert short.evaluate('document.documentElement.scrollWidth <= innerWidth')
    short.screenshot(path=str(reports / 'taste-match-short.png'))
    said, href = open_short(status=404, json={'error': 'not_found'})
    assert 'run out' in said and href is None
    for bad in ({'key': secret[:-1] + '1'}, {'json': {'data': 'A' * 80}}, {'json': {}}):
        said, href = open_short(**bad)
        assert 'incomplete' in said and href is None, (bad, said)
    for down in ({'fail': True}, {'status': 503, 'json': {}}):
        said, href = open_short(**down)
        assert 'reach' in said and href == f'intent://match/WebAndApp2{secret}#Intent;scheme=opentune;package=com.opentune;end'
    browser.close()
print('Taste Match link checks passed at 320–768px; broken links cannot launch the app.')
