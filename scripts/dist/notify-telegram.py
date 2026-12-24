#!/usr/bin/env python3
"""Post a single public, regular release announcement after publication."""
import html
import json
import os
import re
import subprocess
import sys
import urllib.request

from release_notification import api, validate_release, sections, units, bounded_sections, load_release, NoRedirect

CHANNEL = '@glucyorg'
DISCUSSION = 'https://t.me/glucy_chat'
TOKEN_ENV = 'GLUCY_TELEGRAM_BOT_TOKEN'
LIMIT = 4096


def render(tag, url, body):
    title = f'<b>Glucy {html.escape(tag)}</b>'
    footer = f'<a href="{html.escape(url, quote=True)}">Downloads and full changelog</a>\nDiscussion: {DISCUSSION}'

    def compose(groups, selected, extra):
        content = [title]
        for (heading, _), lines in zip(groups, selected):
            if lines:
                prefix = '<b>' + html.escape(heading) + '</b>\n' if heading else ''
                content.append(prefix + '\n'.join(html.escape(line) for line in lines))
        if extra:
            content.append('More changes in the full changelog.')
        content.append(footer)
        return '\n\n'.join(content)

    return bounded_sections(body, compose, LIMIT)


def send(token, message):
    if not re.fullmatch(r'[0-9]+:[A-Za-z0-9_-]+', token):
        raise ValueError('Invalid Telegram bot token format')
    request = urllib.request.Request(
        f'https://api.telegram.org/bot{token}/sendMessage',
        data=json.dumps({'chat_id': CHANNEL, 'text': message, 'parse_mode': 'HTML',
                         'link_preview_options': {'is_disabled': True}}).encode(),
        headers={'Content-Type': 'application/json'}, method='POST')
    opener = urllib.request.build_opener(NoRedirect())
    with opener.open(request, timeout=20) as response:
        result = json.loads(response.read(65536))
    if result.get('ok') is not True or not isinstance(result.get('result', {}).get('message_id'), int):
        raise ValueError('Telegram did not confirm delivery')
    return result['result']['message_id']


def main():
    token = os.environ.get(TOKEN_ENV, '')
    if not token:
        print('Telegram announcement skipped: release bot is not configured.')
        return 0
    try:
        tag, url, body = load_release(api)
        message = render(tag, url, body)
    except (ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError):
        print('::warning::Telegram announcement skipped: could not validate the published release.')
        return 1
    try:
        message_id = send(token, message)
    except Exception:
        # A timed-out POST may have succeeded. Never retry automatically and
        # never print API errors, response content, or a token-bearing request URL.
        print('::warning::Telegram announcement was not confirmed. Check the channel before posting manually.')
        return 1
    print(f'Telegram announcement posted: https://t.me/glucyorg/{message_id}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
