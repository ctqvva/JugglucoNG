#!/usr/bin/env python3
"""Post a single public, regular release announcement after publication."""
import html
import json
import os
import re
import subprocess
import sys
import urllib.request

import official_repo

CHANNEL = '@glucyorg'
DISCUSSION = 'https://t.me/glucy_chat'
TOKEN_ENV = 'GLUCY_TELEGRAM_BOT_TOKEN'
LIMIT = 4096
VERSION = re.compile(r'[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9.-]+)?')
PR_URL = r'https://github\.com/ctqvva/(?:Glucy|JugglucoNG)/pull/[0-9]+'
TRANSLATED_INTRO = re.compile(r'^(?:Русский|Deutsch|Español|Français|Português|Polski|中文)\s*[:：]')


def api(path):
    # Do not expose the Telegram token to the GitHub CLI subprocess.
    env = dict(os.environ)
    env.pop(TOKEN_ENV, None)
    result = subprocess.run(['gh', 'api', path], env=env, text=True, capture_output=True,
                            timeout=20, check=True)
    return json.loads(result.stdout)


def validate_release(release, repo, tag):
    if repo not in official_repo.NAMES or not VERSION.fullmatch(tag):
        raise ValueError('Invalid release repository or version')
    url = f'https://github.com/{repo}/releases/tag/{tag}'
    if (release.get('tag_name') != tag or release.get('html_url') != url
            or release.get('draft') is not False or release.get('prerelease') is not False
            or not release.get('published_at')):
        raise ValueError('Not a published regular release matching the requested version')
    expected = {f'Glucy-{tag}{suffix}.apk' for suffix in ('', '-dub', '-wear', '-wear-dub')}
    expected.add('update-manifest.json')
    assets = release.get('assets') or []
    names = [a.get('name') for a in assets]
    for name in expected:
        if names.count(name) != 1:
            raise ValueError('Missing or duplicate release asset')
        asset = assets[names.index(name)]
        if (asset.get('state') != 'uploaded' or not isinstance(asset.get('size'), int)
                or asset['size'] <= 0 or asset.get('browser_download_url') !=
                f'https://github.com/{repo}/releases/download/{tag}/{name}'):
            raise ValueError('Invalid release asset')
    return url


def plain_markdown(line):
    """Keep the prose of approved notes, not arbitrary Markdown link targets."""
    line = re.sub(r'!\[[^\]]*\]\([^)]*\)', '', line)
    line = re.sub(r'\[([^\]]+)\]\([^)]*\)', r'\1', line)
    line = re.sub(r'\*\*(.+?)\*\*|__(.+?)__', lambda m: m[1] or m[2], line)
    line = re.sub(r'`([^`]+)`', r'\1', line)
    return line.strip()


def sections(body):
    """Parse simple Markdown notes into ordered headings and atomic prose/bullets."""
    groups = [('', [])]
    in_code = False
    pending = []
    bullet_indent = None
    blank = False

    def metadata(line):
        return (re.match(r'^\**Full [Cc]hangelog\**:', line)
                or TRANSLATED_INTRO.match(line)
                or re.match(r'^\[#\d+\]\(', line)
                or re.fullmatch(PR_URL, line)
                or re.match(r'^PRs?:\s*' + PR_URL, line))

    def flush():
        nonlocal pending, bullet_indent, blank
        if pending and not metadata(pending[0]):
            line = ' '.join(pending)
            # GitHub automatically generated notes append authors and individual PR URLs.
            line = re.sub(r'\s+by @\S+ in ' + PR_URL + r'\s*$', '', line)
            line = plain_markdown(line)
            if line:
                groups[-1][1].append(('• ' if bullet_indent is not None else '') + line)
        pending = []
        bullet_indent = None
        blank = False

    for raw in body.splitlines():
        raw = raw.expandtabs(4)
        line = raw.strip()
        indent = len(raw) - len(raw.lstrip())
        if line.startswith(('```', '~~~')):
            flush()
            in_code = not in_code
            continue
        if in_code:
            continue
        if not line:
            blank = True
            continue
        if re.fullmatch(r'[-*_]{3,}', line):
            flush()
            continue
        heading = re.match(r'^#{1,6}\s+(.+)$', line)
        if heading:
            flush()
            title = plain_markdown(heading[1])
            if title.lower() in ('contributors', 'new contributors'):
                break  # Full attribution is available in the linked release.
            groups.append((title, []))
            continue
        bullet = re.match(r'^\s*(?:[-*+]|\d+\.)\s+(.+)$', raw)
        # A soft-wrapped or indented continuation stays with its opening
        # paragraph/bullet, so the length cap cannot drop only half an instruction.
        indented_continuation = bullet_indent is not None and indent >= bullet_indent
        if bullet and not indented_continuation:
            flush()
            bullet_indent = bullet.start(1)
            pending.append(bullet[1])
        else:
            if not indented_continuation and (blank or metadata(line)):
                flush()
            pending.append(line)
            blank = False
    flush()
    return [group for group in groups if group[1]]


def units(value):
    # Conservative cap, including HTML markup and supplementary characters.
    return len(value.encode('utf-16-le')) // 2


def render(tag, url, body):
    title = f'<b>Glucy {html.escape(tag)}</b>'
    footer = f'<a href="{html.escape(url, quote=True)}">Downloads and full changelog</a>\nDiscussion: {DISCUSSION}'
    groups = sections(body or '')
    selected = [[] for _ in groups]

    def compose(extra=False):
        content = [title]
        for (heading, _), lines in zip(groups, selected):
            if lines:
                prefix = '<b>' + html.escape(heading) + '</b>\n' if heading else ''
                content.append(prefix + '\n'.join(html.escape(line) for line in lines))
        if extra:
            content.append('More changes in the full changelog.')
        content.append(footer)
        return '\n\n'.join(content)

    # Round-robin across sections before adding more bullets; the final output
    # keeps source section order and does not cut a sentence or HTML entity.
    omitted = False
    length = max((len(lines) for _, lines in groups), default=0)
    for pos in range(length):
        for index, (_, lines) in enumerate(groups):
            if pos >= len(lines):
                continue
            selected[index].append(lines[pos])
            if units(compose(extra=True)) > LIMIT:
                selected[index].pop()
                omitted = True
    return compose(extra=omitted)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None  # Never forward a token-bearing URL to another host.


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
        repo = official_repo.require_context()
        tag = os.environ['TAG']
        sha = os.environ['GITHUB_SHA']
        if (os.environ.get('GITHUB_REF') != 'refs/heads/main'
                or not VERSION.fullmatch(tag) or not re.fullmatch(r'[0-9a-f]{40}', sha)):
            raise ValueError('Invalid trusted release context')
        reference = api(f'repos/{repo}/git/ref/tags/{tag}')
        target = reference.get('object', {})
        if target.get('type') != 'commit' or target.get('sha') != sha:
            raise ValueError('Release tag does not match the published source commit')
        release = api(f'repos/{repo}/releases/tags/{tag}')
        url = validate_release(release, repo, tag)
        message = render(tag, url, release.get('body'))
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
