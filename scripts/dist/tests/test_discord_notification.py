import contextlib
import importlib.util
import io
import json
import os
import unittest
from pathlib import Path
from unittest.mock import patch, MagicMock

from test_telegram_notification import REPO, TAG, SHA, URL, release
import release_notification

spec = importlib.util.spec_from_file_location('notify_discord', Path(__file__).resolve().parents[1] / 'notify-discord.py')
notify = importlib.util.module_from_spec(spec)
spec.loader.exec_module(notify)
WEBHOOK = 'https://discord.com/api/webhooks/123456789012345678/fake_secret'


class DiscordNotificationTests(unittest.TestCase):
    def env(self):
        return {'GITHUB_REPOSITORY': REPO, 'GITHUB_REPOSITORY_ID': '1103477332',
                'GITHUB_REPOSITORY_OWNER_ID': '3178592', 'GITHUB_REF': 'refs/heads/main',
                'GITHUB_SHA': SHA, 'TAG': TAG, notify.WEBHOOK_ENV: WEBHOOK}

    def test_one_embed_no_mentions_and_safe_markup(self):
        payload = notify.render(TAG, URL, '### Changes\n- @everyone @here <@123> <@&456> *literal*\n- [fix](https://evil.invalid)')
        self.assertEqual(payload['allowed_mentions'], {'parse': []})
        self.assertEqual(len(payload['embeds']), 1)
        embed = payload['embeds'][0]
        self.assertEqual(embed['title'], f'Glucy {TAG}')
        self.assertEqual(embed['url'], URL)
        description = embed['description']
        self.assertIn('**Changes**', description)
        self.assertIn('\\*literal\\*', description)
        self.assertIn('• fix', description)
        self.assertIn(URL, description)
        for junk in ('@everyone', '@here', '<@123>', '<@&456>', 'evil.invalid'):
            self.assertNotIn(junk, description)

    def test_cap_omits_whole_wrapped_instructions_and_represents_later_headings(self):
        body = '### Migration\n- Install over the existing app. ' + '🌡' * 1900
        body += '\n  Do not uninstall first. ' + 'x' * 500
        body += '\n### Changes\n' + '\n'.join(f'- Fix {i} ' + '🌡' * 120 for i in range(500))
        body += '\n### Wear OS\n- Later section'
        embed = notify.render(TAG, URL, body)['embeds'][0]
        self.assertLessEqual(release_notification.units(embed['description']), notify.LIMIT)
        self.assertLessEqual(release_notification.units(embed['title']), 256)
        self.assertLessEqual(sum(release_notification.units(embed[name]) for name in ('title', 'description')), 6000)
        self.assertIn('Later section', embed['description'])
        self.assertNotIn('Install over the existing app', embed['description'])
        self.assertNotIn('Do not uninstall first', embed['description'])
        self.assertIn('More changes in the full changelog.', embed['description'])

    def test_no_webhook_means_no_api_or_send(self):
        with patch.dict(os.environ, {}, clear=True), patch.object(notify, 'api') as api, patch.object(notify, 'send') as send:
            self.assertEqual(notify.main(), 0)
        api.assert_not_called()
        send.assert_not_called()

    def test_invalid_urls_fail_before_request(self):
        for url in ('http://discord.com/api/webhooks/123/token',
                    'https://discord.com.evil.invalid/api/webhooks/123/token',
                    'https://discord.com@evil.invalid/api/webhooks/123/token',
                    'https://evil.invalid@discord.com/api/webhooks/123/token',
                    'https://discord.com:443/api/webhooks/123/token',
                    'https://discord.com/api/webhooks/123/token?thread_id=1',
                    'https://discord.com/api/webhooks/123/token#fragment',
                    'https://discord.com/api/webhooks/123/token/other',
                    'https://discord.com/api/webhooks/123/to%2fken',
                    WEBHOOK + '\n'):
            with self.subTest(url=url), patch.object(notify.urllib.request, 'build_opener') as opener:
                with self.assertRaises(ValueError):
                    notify.send(url, {})
                opener.assert_not_called()

    def test_exact_published_context_required(self):
        reference = {'object': {'type': 'commit', 'sha': SHA}}
        for env, ref, rel in (
            ({'GITHUB_REPOSITORY_ID': '1'}, reference, release()),
            ({'GITHUB_REPOSITORY_OWNER_ID': '1'}, reference, release()),
            ({'GITHUB_REF': 'refs/heads/test'}, reference, release()),
            ({'TAG': 'nightly-2026-12-24'}, reference, release()),
            ({}, {'object': {'type': 'commit', 'sha': 'b' * 40}}, release()),
            ({}, reference, dict(release(), draft=True)),
            ({}, reference, dict(release(), prerelease=True)),
            ({}, reference, dict(release(), assets=[])),
        ):
            with self.subTest(env=env, ref=ref), patch.dict(os.environ, dict(self.env(), **env), clear=True), \
                    patch.object(notify, 'api', side_effect=[ref, rel]), patch.object(notify, 'send') as send:
                self.assertEqual(notify.main(), 1)
                send.assert_not_called()

    def test_request_confirmation_and_no_redirects(self):
        opener = MagicMock()
        response = opener.open.return_value.__enter__.return_value
        response.read.return_value = b'{"id":"123"}'
        with patch.object(notify.urllib.request, 'build_opener', return_value=opener):
            notify.send(WEBHOOK, notify.render(TAG, URL, '- A change'))
        request = opener.open.call_args.args[0]
        self.assertEqual(request.full_url, WEBHOOK + '?wait=true')
        self.assertEqual(request.method, 'POST')
        self.assertEqual(json.loads(request.data)['allowed_mentions'], {'parse': []})
        opener.open.assert_called_once()
        self.assertIsNone(notify.NoRedirect().redirect_request(None, None, None, None, None))

    def test_ambiguous_request_never_retries_or_logs_url(self):
        with patch.dict(os.environ, self.env(), clear=True), \
                patch.object(notify, 'api', side_effect=[{'object': {'type': 'commit', 'sha': SHA}}, release()]), \
                patch.object(notify, 'send', side_effect=TimeoutError(WEBHOOK)) as send, \
                contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(notify.main(), 1)
        send.assert_called_once()
        self.assertNotIn('fake_secret', output.getvalue())
        self.assertIn('Check the channel', output.getvalue())

    def test_neither_notification_credential_reaches_github_cli(self):
        with patch.dict(os.environ, dict(self.env(), GLUCY_TELEGRAM_BOT_TOKEN='123:fake_secret'), clear=True), \
                patch.object(release_notification.subprocess, 'run', return_value=MagicMock(stdout='{}')) as run:
            release_notification.api('repos/test')
        env = run.call_args.kwargs['env']
        self.assertNotIn(notify.WEBHOOK_ENV, env)
        self.assertNotIn('GLUCY_TELEGRAM_BOT_TOKEN', env)


if __name__ == '__main__':
    unittest.main()
