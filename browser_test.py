from playwright.sync_api import sync_playwright, expect

with sync_playwright() as pw:
    browser = pw.chromium.launch(channel="chrome")
    page = browser.new_page(viewport={"width": 1320, "height": 932})
    page.goto("http://localhost:8100")
    payload = b"Quarterly metrics\n"
    page.locator("#file").set_input_files(
        {"name": "metrics.csv", "mimeType": "text/csv", "buffer": payload}
    )
    expect(page.get_by_text("metrics.csv", exact=True)).to_be_visible(timeout=15000)
    with page.expect_download() as received:
        page.get_by_text("Download ↓").first.click()
    assert received.value.path().read_bytes() == payload
    page.screenshot(path="artifacts/dashboard.png")
    browser.close()
