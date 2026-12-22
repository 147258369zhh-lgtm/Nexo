"""Mutation tests over the shipping source manifest. No Gradle, ADB or signing inputs."""

import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

from verify_nexo_identity import (
    A,
    APP,
    NS,
    ROOT,
    check_apk,
    check_display_text,
    check_manifest,
    check_outgoing_const,
    check_source,
    check_outgoing_identifiers,
    text,
)


class NexoIdentityGateTest(unittest.TestCase):
    def setUp(self):
        self.root = ET.parse(ROOT / 'app/src/main/AndroidManifest.xml').getroot()
        self.app = self.root.find('application')

    def component(self, suffix):
        return next(n for n in self.app if n.get(A + 'name') == NS + '.' + suffix)

    def test_localized_self_name_does_not_regress(self):
        for legacy in ('Welcome to Eta', 'Nexa settings', 'NEXUS'):
            with self.subTest(legacy=legacy), self.assertRaisesRegex(ValueError, 'display resource'):
                check_display_text(legacy, 'test')
        check_display_text('Nexo beta metadata', 'test')

    def test_third_party_real_names_are_not_app_identity(self):
        ET.SubElement(self.app, 'service', {A + 'name': 'com.example.nexus.RecognitionService'})
        check_manifest(self.root)

    def test_no_additional_legacy_shim_or_alias(self):
        for tag, name in [('activity-alias', NS + '.Alias'), ('service', 'io.github.mangi.eta.Extra'),
                          ('provider', 'io.github.mangi.nexus.Provider')]:
            with self.subTest(tag=tag):
                extra = ET.SubElement(self.app, tag, {A + 'name': name})
                with self.assertRaises(ValueError):
                    check_manifest(self.root)
                self.app.remove(extra)

    def test_extra_owned_component_cannot_use_install_id_as_namespace(self):
        ET.SubElement(self.app, 'service', {A + 'name': APP + '.Extra'})
        with self.assertRaisesRegex(ValueError, 'namespace'):
            check_manifest(self.root)

    def test_retired_notebook_service_cannot_return(self):
        ET.SubElement(self.app, 'service', {A + 'name': NS + '.agent.workflow.NotebookRecordingService'})
        with self.assertRaisesRegex(ValueError, 'NotebookRecordingService'):
            check_manifest(self.root)

    def test_mcp_oauth_route_must_remain_distinct(self):
        callback = self.component('agent.mcp.McpOAuthCallbackActivity')
        callback.find('intent-filter/data').set(A + 'scheme', 'nexo')
        with self.assertRaisesRegex(ValueError, 'McpOAuthCallbackActivity'):
            check_manifest(self.root)

    def test_component_type_matters(self):
        self.component('agent.voice.NexoRecognitionService').tag = 'receiver'
        with self.assertRaisesRegex(ValueError, 'NexoRecognitionService'):
            check_manifest(self.root)

    def test_sandbox_must_be_private_and_isolated(self):
        service = self.component('agent.plugin2.Plugin2SandboxService')
        for attr, value in [('isolatedProcess', 'false'), ('process', ''), ('exported', 'true')]:
            with self.subTest(attr=attr):
                original = service.get(A + attr)
                service.set(A + attr, value)
                with self.assertRaisesRegex(ValueError, 'Sandbox'):
                    check_manifest(self.root)
                service.set(A + attr, original)

    def test_oauth_scheme_must_be_on_the_right_route(self):
        callback = self.component('agent.capability.CapabilityOAuthCallbackActivity')
        callback.find('intent-filter/data').set(A + 'path', '/other')
        with self.assertRaisesRegex(ValueError, 'OAuth'):
            check_manifest(self.root)

    def test_provider_must_own_its_authority(self):
        self.component('agent.accessibility.AgentAccessibilityHealthProvider').set(A + 'authorities', APP + '.other')
        with self.assertRaisesRegex(ValueError, 'authority'):
            check_manifest(self.root)

    def test_artifact_filename_manifest_and_compiled_labels(self):
        # Model the decoded fields, including apkanalyzer's numeric signature protectionLevel.
        for node in self.root.iter():
            for key, value in node.attrib.items():
                node.set(key, value.replace('${applicationId}', APP))
        self.root.set('package', APP)
        self.root.set(A + 'versionName', '1.0+sample')
        self.root.find('permission').set(A + 'protectionLevel', '0x2')
        name = 'Nexo-v1.0+sample.apk'
        labels = "application-label:'Nexo'\napplication-label-zh-Hans:'Nexo'\napplication-label-zh-Hant:'Nexo'"
        check_apk(self.root, name, labels)
        for bad in ['Nexus-v1.0+sample.apk', 'Nexo-v1.0.apk']:
            with self.subTest(name=bad), self.assertRaisesRegex(ValueError, 'filename'):
                check_apk(self.root, bad, labels)
        for index in range(3):
            bad = labels.splitlines()
            bad[index] = bad[index].replace('Nexo', 'Nexus')
            with self.subTest(locale=index), self.assertRaisesRegex(ValueError, 'label'):
                check_apk(self.root, name, '\n'.join(bad))
        self.root.set('package', 'io.github.zhh_lgtm.nexus')
        with self.assertRaisesRegex(ValueError, 'APK package'):
            check_apk(self.root, name, labels)

    def test_source_identity_check_passes(self):
        check_source(ROOT)

    def test_current_identity_declarations_reject_modified_values(self):
        for filename, value, error in [
            ('NexoBackupOptions.kt', '.nexo-backup', 'FULL suffix'),
            ('NexoFullBackupArchive.kt', '= SWITCH_BACKUP_FORMAT', 'delegate'),
            ('SwitchPhoneBackupManifest.kt', 'nexo-switch-backup', 'SWITCH_BACKUP_FORMAT'),
            ('SwitchPhoneBackupManifest.kt', 'manifest.json', 'SWITCH_MANIFEST_ENTRY'),
            ('NexoBackupDocument.kt', 'nexo-backup', 'FORMAT'),
            ('McpPortableCodec.kt', 'nexo-mcp-connections/v1', 'SCHEMA'),
            ('SkillCatalogParser.kt', 'nexo-skill-catalog/v1', 'SCHEMA'),
            ('A2APairingCode.kt', 'nexo-a2a://pair?payload=', 'PREFIX'),
            ('ApiConnectorModels.kt', 'nexo://capability-oauth/callback', 'REDIRECT_URI'),
            ('McpOAuthClient.kt', 'io.github.nexo.app://oauth/mcp', 'NEXO_MCP_OAUTH_REDIRECT_URI'),
        ]:
            def modified(path):
                original = text(path)
                return original.replace(value, 'eta') if path.name == filename else original

            with self.subTest(file=filename, field=error), patch('verify_nexo_identity.text', modified):
                with self.assertRaisesRegex(ValueError, error):
                    check_outgoing_identifiers(ROOT)

    def test_outgoing_const_matcher_handles_typed_internal_and_rejects_legacy(self):
        check_outgoing_const('    const val SUFFIX: String = ".nexo-backup"\n', 'SUFFIX', '.nexo-backup', 'sample.kt')
        check_outgoing_const('internal const val SWITCH_BACKUP_FORMAT: String = "nexo-switch-backup"\n',
                             'SWITCH_BACKUP_FORMAT', 'nexo-switch-backup', 'sample.kt')
        check_outgoing_const('    private const val FORMAT = "nexo-backup"\n', 'FORMAT', 'nexo-backup', 'sample.kt')
        with self.assertRaisesRegex(ValueError, 'outgoing FORMAT must be nexo-switch-backup'):
            check_outgoing_const('internal const val FORMAT: String = "eta-backup"\n',
                                 'FORMAT', 'nexo-switch-backup', 'sample.kt')


if __name__ == '__main__':
    unittest.main()
