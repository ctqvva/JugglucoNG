#!/usr/bin/env python3
"""Post the public regular release changelog to a dedicated Discord webhook."""
import json
import os
import re
import subprocess
import sys
import urllib.request

from release_notification import api, bounded_sections, load_release, NoRedirect, units

WEBHOOK_ENV = 'GLUCY_DISCORD_RELEASE_WEBHOOK_URL'
WEBHOOK_URL = re.compile(r'https://discord\.com/api/webhooks/[0-9]+/[A-Za-z0-9_-]+')
LIMIT = 4096


def escape_markdown(text):
    # The only intentional formatting is our own section headings and release link.
    # Neutralize mentions and Discord custom markup independently of allowed_mentions.
    text = text.replace('@', '@\u200b')
    return re.sub(r'([\\*_~`|\[\]<>])', r'\\\1', text)


def render(tag, url, body):
    title = f'Glucy {tag}'
    footer = f'[Downloads and full changelog]({url})'
    if units(title) > 256 or units(footer) > LIMIT:
        raise ValueError('Release identifier exceeds Discord embed limits')

    def compose(groups, selected, extra):
        content = []
        for (heading, _), lines in zip(groups, selected):
            if lines:
                prefix = '**' + escape_markdown(heading) + '**\n' if heading else ''
                content.append(prefix + '\n'.join(escape_markdown(line) for line in lines))
        if extra:
            content.append('More changes in the full changelog.')
        content.append(footer)
        return '\n\n'.join(content)

    description = bounded_sections(body, compose, LIMIT)
    return {'embeds': [{'title': title, 'url': url, 'description': description}],
            'allowed_mentions': {'parse': []}}


def send(webhook, payload):
    if not WEBHOOK_URL.fullmatch(webhook):
        raise ValueError('Invalid Discord incoming webhook URL')
    request = urllib.request.Request(
        webhook + '?wait=true', data=json.dumps(payload).encode(),
        headers={'Content-Type': 'application/json', 'User-Agent': 'GlucyReleaseNotifier/1.0'},
        method='POST')
    opener = urllib.request.build_opener(NoRedirect())
    with opener.open(request, timeout=20) as response:
        result = json.loads(response.read(65536))
    if not isinstance(result, dict) or not re.fullmatch(r'[0-9]+', str(result.get('id', ''))):
        raise ValueError('Discord did not confirm delivery')


def main():
    webhook = os.environ.get(WEBHOOK_ENV, '')
    if not webhook:
        print('Discord announcement skipped: release webhook is not configured.')
        return 0
    try:
        tag, url, body = load_release(api)
        payload = render(tag, url, body)
    except (ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError):
        print('::warning::Discord announcement skipped: could not validate the published release.')
        return 1
    try:
        send(webhook, payload)
    except Exception:
        # Never retry/print an ambiguous POST error or secret-bearing URL.
        print('::warning::Discord announcement was not confirmed. Check the channel before posting manually.')
        return 1
    print('Discord release announcement posted.')
    return 0


if __name__ == '__main__':
    sys.exit(main())
