import glob, html, re
for f in glob.glob("app/build/test-results/**/*.xml", recursive=True):
    for m in re.findall(r'<failure message="([^"]*)', open(f).read()):
        print("::error::" + html.unescape(m)[:300].replace("\n", " "))
