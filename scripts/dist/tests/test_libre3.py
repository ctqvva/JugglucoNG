import lzma
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from test_dist import module

dist = module('dist')
PAYLOAD = b'{"fixture":true}'


class Libre3Distribution(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.assets = self.root / 'assets'

    def test_build_and_runtime_use_the_same_pin_and_asset(self):
        driver = dist.ROOT / 'Common/src/main/java/tk/glucodata/drivers/libre3'
        source = (driver / 'Libre3IdentityProvisioning.kt').read_text()
        for value in (dist.LIBRE3_ASSET, dist.LIBRE3_SHA256, *dist.LIBRE3_MIRRORS):
            self.assertIn(f'"{value}"', source)

    @patch.object(dist, 'LIBRE3_SHA256', dist.digest(PAYLOAD))
    def test_local_input_is_verified_without_network(self):
        local = self.root / 'local'
        with patch.dict(os.environ, LIBRE3_IDENTITY_FILE=str(local)), patch.object(dist.subprocess, 'check_output') as curl:
            local.write_bytes(b'wrong')
            with self.assertRaisesRegex(ValueError, 'checksum'):
                dist.prepare_libre3_assets(self.assets)
            self.assertFalse(self.assets.exists())
            local.write_bytes(PAYLOAD)
            dist.prepare_libre3_assets(self.assets)
            self.assertEqual((self.assets / dist.LIBRE3_ASSET).read_bytes(), PAYLOAD)
            curl.assert_not_called()

    @patch.object(dist, 'LIBRE3_SHA256', dist.digest(PAYLOAD))
    def test_only_a_verified_mirror_can_supply_the_asset(self):
        with patch.dict(os.environ, LIBRE3_IDENTITY_FILE=''), patch.object(dist.subprocess, 'check_output') as curl:
            curl.return_value = b'bad'
            with self.assertRaisesRegex(ValueError, 'Could not verify'):
                dist.prepare_libre3_assets(self.assets)
            self.assertFalse(self.assets.exists())
            curl.side_effect = [b'bad', lzma.compress(PAYLOAD)]
            dist.prepare_libre3_assets(self.assets)
            self.assertEqual((self.assets / dist.LIBRE3_ASSET).read_bytes(), PAYLOAD)

    def test_bounded_input_and_single_complete_archive(self):
        huge = bytes(dist.LIBRE3_LIMIT + 1)
        archive = lzma.compress(PAYLOAD)
        for data in (huge, lzma.compress(huge), archive[:-1], archive + b'junk'):
            with self.assertRaisesRegex(ValueError, 'versized'):
                dist.libre3_payload(data)

    @patch.object(dist, 'LIBRE3_SHA256', dist.digest(PAYLOAD))
    def test_stage_requires_exactly_one_pinned_asset(self):
        with patch.object(dist, 'ROOT', self.root), patch.object(dist, 'verify_apk'), patch.object(dist, 'filename', return_value='app.apk'):
            apk = self.root / 'Common/build/outputs/apk/mobile/release/app.apk'
            apk.parent.mkdir(parents=True)
            entry = 'assets/' + dist.LIBRE3_ASSET
            for entries in ([], [b'wrong'], [PAYLOAD, PAYLOAD]):
                with zipfile.ZipFile(apk, 'w') as z:
                    if entries:
                        z.writestr(entry, entries[0])
                    if len(entries) == 2:
                        with self.assertWarns(UserWarning):
                            z.writestr(entry, entries[1])
                with self.assertRaisesRegex(ValueError, 'Libre 3'):
                    dist.stage('phone')
                self.assertFalse((self.root / 'build/dist/phone').exists())
            with zipfile.ZipFile(apk, 'w') as z:
                z.writestr(entry, PAYLOAD)
            dist.stage('phone')
            dist.verify_libre3_asset(self.root / 'build/dist/phone/app.apk')
