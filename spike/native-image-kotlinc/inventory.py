#!/usr/bin/env python3
import json
import re
import subprocess
from pathlib import Path

here = Path(__file__).resolve().parent
response = subprocess.run(
    ['gh', 'api', '--paginate', '--slurp', 'repos/JetBrains/kotlin/releases?per_page=100'],
    capture_output=True, text=True,
)
if response.returncode:
    print('GitHub release inventory failed')
    exit(1)
releases = [r for page in json.loads(response.stdout) for r in page]
floor_date = next(r['published_at'] for r in releases if r['tag_name'] == 'v2.3.0')
rows = []
for release in sorted(releases, key=lambda r: r['published_at']):
    match = re.fullmatch(r'v(2\.[345]\.\d+)(?:-.+)?', release['tag_name'])
    if not match or tuple(map(int, match[1].split('.'))) > (2, 5, 0):
        continue
    if release['published_at'] < floor_date:
        continue
    assets = release['assets']
    rows.append(dict(
        tag=release['tag_name'], prerelease=release['prerelease'],
        published_at=release['published_at'], url=release['html_url'],
        assets=[dict(name=a['name'], digest=a.get('digest'), url=a['browser_download_url'])
                for a in assets if 'native-image' in a['name'] or 'graalvm' in a['name']],
    ))
(here / 'assets.json').write_text(json.dumps(rows, indent=2) + '\n')
for row in rows:
    print(row['tag'], len(row['assets']))
