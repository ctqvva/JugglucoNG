"""Shared validation and bounded changelog parsing for public release notifications."""
import json
import os
import re
import subprocess
import urllib.request

import official_repo

VERSION = re.compile(r'[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9.-]+)?')
PR_URL = r'https://github\.com/ctqvva/(?:Glucy|JugglucoNG)/pull/[0-9]+'
TRANSLATED_INTRO = re.compile(r'^(?:Русский|Deutsch|Español|Français|Português|Polski|中文)\s*[:：]')


def api(path):
    # Never expose notification credentials to the GitHub CLI subprocess.
    env = dict(os.environ)
    for name in ('GLUCY_TELEGRAM_BOT_TOKEN', 'GLUCY_DISCORD_RELEASE_WEBHOOK_URL'):
        env.pop(name, None)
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
    # Conservative cap, including markup and supplementary characters.
    return len(value.encode('utf-16-le')) // 2


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None  # Never forward a token-bearing URL to another host.


def load_release(api):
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
    return tag, url, release.get('body')


def bounded_sections(body, compose, limit):
    groups = sections(body or '')
    selected = [[] for _ in groups]

    def format_selected(extra=False):
        return compose(groups, selected, extra)

    # Round-robin across sections before adding more bullets; the final output
    # keeps source section order and does not cut a sentence or a markup escape.
    omitted = False
    length = max((len(lines) for _, lines in groups), default=0)
    for pos in range(length):
        for index, (_, lines) in enumerate(groups):
            if pos >= len(lines):
                continue
            selected[index].append(lines[pos])
            if units(format_selected(extra=True)) > limit:
                selected[index].pop()
                omitted = True
    return format_selected(extra=omitted)
