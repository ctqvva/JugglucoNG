import os
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import official_repo
import dist


class OfficialRepository(unittest.TestCase):
    def env(self, name):
        return {'GITHUB_REPOSITORY': name, 'GITHUB_REPOSITORY_ID': str(official_repo.REPOSITORY_ID),
                'GITHUB_REPOSITORY_OWNER_ID': str(official_repo.OWNER_ID)}

    def test_exact_repository_identity_across_rename(self):
        for name in official_repo.NAMES:
            with patch.dict(os.environ, self.env(name), clear=True):
                self.assertEqual(official_repo.require_context(), name)
                self.assertEqual(official_repo.name(), name)
            for key, wrong in [('GITHUB_REPOSITORY_ID', '1'), ('GITHUB_REPOSITORY_OWNER_ID', '1'),
                               ('GITHUB_REPOSITORY', 'evil/Glucy')]:
                with patch.dict(os.environ, dict(self.env(name), **{key: wrong}), clear=True):
                    with self.assertRaises(ValueError):
                        official_repo.require_context()
        with patch.dict(os.environ, {'GITHUB_REPOSITORY': official_repo.CURRENT_NAME}, clear=True):
            with self.assertRaises(ValueError):
                official_repo.require_context()

    def test_local_api_canonical_name_is_bound_to_immutable_identity(self):
        for name in official_repo.NAMES:
            metadata = {'id': official_repo.REPOSITORY_ID, 'owner': {'id': official_repo.OWNER_ID}, 'full_name': name}
            self.assertEqual(official_repo.canonical(metadata), name)
            with self.assertRaises(ValueError):
                official_repo.canonical(dict(metadata, id=1))
            with self.assertRaises(ValueError):
                official_repo.canonical(dict(metadata, owner={'id': 1}))

    def test_release_asset_alias_paths_and_both_filename_generations(self):
        tag = '1.3.4-Alpha'
        for repo in official_repo.NAMES:
            for prefix in ('Glucy', 'JugglucoNG'):
                name = f'{prefix}-{tag}.apk'
                url = f'https://github.com/{repo}/releases/download/{tag}/{name}'
                asset = {'name': name, 'state': 'uploaded', 'size': 1, 'browser_download_url': url}
                release = {'tag_name': tag, 'assets': [asset]}
                for requested_repo in official_repo.NAMES:
                    self.assertEqual(dist.published_apk_url(release, requested_repo, ''), url)
                asset['browser_download_url'] = url.replace(repo, 'evil/Glucy')
                with self.assertRaises(ValueError):
                    dist.published_apk_url(release, official_repo.CURRENT_NAME, '')
