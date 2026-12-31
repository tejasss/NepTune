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
    browser.close()
print('Taste Match link checks passed at 320–768px; broken links cannot launch the app.')
