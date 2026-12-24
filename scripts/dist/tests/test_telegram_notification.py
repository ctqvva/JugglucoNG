import contextlib
import importlib.util
import io
import json
import os
import sys
import unittest
from pathlib import Path
from unittest.mock import patch, MagicMock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
spec = importlib.util.spec_from_file_location('notify_telegram', Path(__file__).resolve().parents[1] / 'notify-telegram.py')
notify = importlib.util.module_from_spec(spec)
spec.loader.exec_module(notify)

TAG = '1.3.5-Alpha'
REPO = 'ctqvva/Glucy'
SHA = 'a' * 40
URL = f'https://github.com/{REPO}/releases/tag/{TAG}'


def release(**kwargs):
    assets = [f'Glucy-{TAG}{suffix}.apk' for suffix in ('', '-dub', '-wear', '-wear-dub')]
    assets.append('update-manifest.json')
    return dict(tag_name=TAG, html_url=URL, draft=False, prerelease=False, published_at='2026-12-24T00:00:00Z',
                body='### Changes\n- A fix', assets=[dict(name=name, state='uploaded', size=100,
                    browser_download_url=f'https://github.com/{REPO}/releases/download/{TAG}/{name}') for name in assets], **kwargs)


class TelegramNotificationTests(unittest.TestCase):
    def test_validate_only_published_complete_regular_release(self):
        self.assertEqual(notify.validate_release(release(), REPO, TAG), URL)
        for field, value in [('draft', True), ('prerelease', True), ('published_at', None), ('tag_name', 'nightly-2026-12-24'),
                             ('html_url', 'https://evil.invalid'), ('assets', [])]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                notify.validate_release(dict(release(), **{field: value}), REPO, TAG)
        data = release()
        data['assets'][1]['browser_download_url'] = 'https://evil.invalid/file.apk'
        with self.assertRaises(ValueError):
            notify.validate_release(data, REPO, TAG)
        data = release()
        data['assets'].append(data['assets'][1])
        with self.assertRaises(ValueError):
            notify.validate_release(data, REPO, TAG)
        with self.assertRaises(ValueError):
            notify.validate_release(release(), 'someone/Glucy', TAG)

    def test_friendly_sections_and_no_pr_credit_wall(self):
        body = '''English intro.
Deutsch: Übersetzung
### Sensors & calibration
- **Driver** keeps 1 < 2 and A & B.
[#21](https://github.com/ctqvva/Glucy/pull/21) by @owner · [#1](https://github.com/ctqvva/Glucy/pull/1) by @owner
### Wear OS
* Use `clock` by @owner in https://github.com/ctqvva/Glucy/pull/123
**Full Changelog:** https://github.com/ctqvva/Glucy/compare/x...y
### New contributors
- @someone'''
        result = notify.render(TAG, URL, body)
        self.assertIn('<b>Sensors &amp; calibration</b>', result)
        self.assertIn('• Driver keeps 1 &lt; 2 and A &amp; B.', result)
        self.assertIn('<b>Wear OS</b>\n• Use clock', result)
        self.assertIn(URL, result)
        self.assertIn(notify.DISCUSSION, result)
        for junk in ('Deutsch', '/pull/', '@owner', '@someone', '/compare/'):
            self.assertNotIn(junk, result)

    def test_long_notes_include_later_sections_without_partial_lines(self):
        body = '### Sensors\n' + '\n'.join(f'- fix{i} ' + '🌡' * 120 for i in range(500))
        body += '\n### Wear OS\n- Later section\n### Integration\n- Link data'
        result = notify.render(TAG, URL, body)
        self.assertLessEqual(notify.units(result), notify.LIMIT)
        self.assertIn('Later section', result)
        self.assertIn('Link data', result)
        self.assertIn('More changes in the full changelog.', result)
        for line in result.splitlines():
            if line.startswith('• fix'):
                self.assertEqual(line.count('🌡'), 120)

    def test_wrapped_paragraphs_and_bullets_are_atomic(self):
        body = """### Migration
Install the update over the old app.
Do not uninstall it first.

- Backup your data before upgrading.
  Keep a copy of the backup offline.
- Follow the next step.
Lazy continuation stays with its opening.
- Read the migration instructions.

  Only use an approved backup.
- Last bullet.
"""
        self.assertEqual(notify.sections(body), [('Migration', [
            'Install the update over the old app. Do not uninstall it first.',
            '• Backup your data before upgrading. Keep a copy of the backup offline.',
            '• Follow the next step. Lazy continuation stays with its opening.',
            '• Read the migration instructions. Only use an approved backup.',
            '• Last bullet.',
        ])])

    def test_size_cap_never_splits_migration_instruction(self):
        for marker in ('', '- '):
            for large_first in (True, False):
                with self.subTest(marker=marker, large_first=large_first):
                    # Either half of this item would fit on its own. Together
                    # they exceed the available budget and must both be omitted.
                    opening = 'Install the matching APK over the existing app.'
                    continuation = 'Do not uninstall the existing app.'
                    padding = 'x' * 3800
                    if large_first:
                        opening += ' ' + padding
                    else:
                        continuation += ' ' + padding
                    body = ('### Migration\n' + marker + opening + '\n'
                            + ('  ' if marker else '') + continuation
                            + '\n\n### Wear OS\n- A small independent improvement')
                    result = notify.render(TAG, URL, body)
                    self.assertLessEqual(notify.units(result), notify.LIMIT)
                    self.assertNotIn('Install the matching APK', result)
                    self.assertNotIn('Do not uninstall', result)
                    self.assertIn('A small independent improvement', result)
                    self.assertIn('More changes in the full changelog.', result)
                    # When both fit, both are present in order in the same item.
                    result = notify.render(TAG, URL, body.replace(padding, ''))
                    self.assertIn('Install the matching APK', result)
                    self.assertIn('Do not uninstall', result)

    def test_missing_secret_does_not_read_or_post_anything(self):
        with patch.dict(os.environ, {}, clear=True), patch.object(notify, 'api') as api, patch.object(notify, 'send') as send:
            self.assertEqual(notify.main(), 0)
        api.assert_not_called()
        send.assert_not_called()

    def env(self):
        return {'GITHUB_REPOSITORY': REPO, 'GITHUB_REPOSITORY_ID': '1103477332',
                'GITHUB_REPOSITORY_OWNER_ID': '3178592', 'GITHUB_REF': 'refs/heads/main',
                'GITHUB_SHA': SHA, 'TAG': TAG, notify.TOKEN_ENV: '123:fake_secret'}

    def test_only_exact_tag_sha_is_announced(self):
        for target in ('b' * 40, SHA):
            with patch.dict(os.environ, self.env(), clear=True), \
                    patch.object(notify, 'api', side_effect=[{'object': {'type': 'commit', 'sha': target}}, release()]), \
                    patch.object(notify, 'send', return_value=123) as send:
                self.assertEqual(notify.main(), int(target != SHA))
                self.assertEqual(send.call_count, int(target == SHA))

    def test_ambiguous_request_failure_never_retries_or_logs_secret(self):
        with patch.dict(os.environ, self.env(), clear=True), \
                patch.object(notify, 'api', side_effect=[{'object': {'type': 'commit', 'sha': SHA}}, release()]), \
                patch.object(notify, 'send', side_effect=TimeoutError('123:fake_secret')) as send, \
                contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(notify.main(), 1)
        send.assert_called_once()
        self.assertNotIn('fake_secret', output.getvalue())
        self.assertIn('Check the channel', output.getvalue())

    def test_telegram_payload_fixed_destination_and_no_real_network(self):
        opener = MagicMock()
        response = opener.open.return_value.__enter__.return_value
        response.read.return_value = json.dumps({'ok': True, 'result': {'message_id': 3}}).encode()
        with patch.object(notify.urllib.request, 'build_opener', return_value=opener):
            self.assertEqual(notify.send('123:test_secret', '<b>test</b>'), 3)
        request = opener.open.call_args.args[0]
        payload = json.loads(request.data)
        self.assertEqual(payload['chat_id'], '@glucyorg')
        self.assertEqual(payload['parse_mode'], 'HTML')
        self.assertTrue(payload['link_preview_options']['is_disabled'])
        self.assertEqual(opener.open.call_count, 1)
        self.assertIsNone(notify.NoRedirect().redirect_request(None, None, None, None, None))


if __name__ == '__main__':
    unittest.main()
