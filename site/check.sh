#!/bin/sh
# Fail unless the six pages exist and index.html links to each of them.
set -eu
if [ "$#" -ne 1 ]; then
  echo "usage: site/check.sh <site-directory>" >&2
  exit 2
fi
root=$1
if [ ! -d "$root" ]; then
  echo "not a directory: $root" >&2
  exit 1
fi
missing=0
for page in overview deploy agent clients certificates security; do
  if [ ! -f "$root/$page.html" ] || [ ! -s "$root/$page.html" ]; then
    echo "missing page: $page.html" >&2
    missing=1
  fi
done
if [ ! -f "$root/index.html" ] || [ ! -s "$root/index.html" ]; then
  echo "missing page: index.html" >&2
  missing=1
fi
if [ ! -f "$root/style.css" ] || [ ! -s "$root/style.css" ]; then
  echo "missing file: style.css" >&2
  missing=1
fi
if [ ! -f "$root/.nojekyll" ]; then
  echo "missing file: .nojekyll" >&2
  missing=1
fi
if [ "$missing" -ne 0 ]; then
  exit 1
fi
python3 - "$root" <<'PY'
import sys
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import unquote, urlsplit

root = Path(sys.argv[1]).resolve()
required = (
    "overview.html",
    "deploy.html",
    "agent.html",
    "clients.html",
    "certificates.html",
    "security.html",
)

class Refs(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.refs = []

    def handle_starttag(self, tag, attrs):
        found = dict(attrs)
        for key in ("href", "src"):
            if key in found:
                self.refs.append(found[key])

pages = {}
for path in sorted(root.glob("*.html")):
    parser = Refs()
    parser.feed(path.read_text(encoding="utf-8"))
    pages[path.name] = parser.refs

if "index.html" not in pages:
    sys.exit("missing page: index.html")

linked = set()
for url in pages["index.html"]:
    parts = urlsplit(url)
    if parts.scheme or parts.netloc:
        continue
    linked.add(Path(unquote(parts.path)).name)

absent = [name for name in required if name not in linked]
if absent:
    sys.exit("index.html does not link to: " + ", ".join(absent))

checked = 0
for name, refs in pages.items():
    for url in refs:
        parts = urlsplit(url)
        if parts.scheme or parts.netloc or url.startswith("#"):
            continue
        if parts.path.startswith("/"):
            sys.exit(f"{name}: root-absolute link is unsafe on Pages: {url}")
        target = (root / unquote(parts.path)).resolve()
        if not target.is_relative_to(root):
            sys.exit(f"{name}: link escapes the site: {url}")
        if not target.is_file():
            sys.exit(f"{name}: missing target: {url}")
        checked += 1

print(f"six pages present; index links to all six; {checked} local links checked")
PY
