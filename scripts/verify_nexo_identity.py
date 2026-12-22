#!/usr/bin/env python3
"""Check Nexo source identity or the decoded manifest and labels of an actual APK."""

import argparse
from pathlib import Path
import re
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
APP = 'io.github.zhh_lgtm.nexo'
NS = 'io.github.mangi.nexo'
A = '{http://schemas.android.com/apk/res/android}'
LEGACY = r'io\.github\.(?:mangi|zhh_lgtm)\.(?:eta|nexa|nexus)\b'
COMPONENTS = {
    'activity': ('ui.MainActivity', 'ui.screens.backup.BackupRestartActivity',
                 'agent.capability.CapabilityOAuthCallbackActivity', 'agent.mcp.McpOAuthCallbackActivity',
                 'ui.components.NexoFullscreenVideoActivity', 'ui.screens.browser.AgentBrowserActivity',
                 'ui.screens.browser.BrowserQrCaptureActivity', 'ui.screens.artwork.NexoWebArtworkActivity',
                 'agent.voice.NexoVoiceAssistActivity'),
    'service': ('agent.plugin2.Plugin2SandboxService', 'agent.voice.NexoVoiceInteractionService',
                'agent.voice.NexoVoiceInteractionSessionService', 'agent.voice.NexoRecognitionService',
                'agent.voice.NexoAssistantOverlayService', 'agent.voice.ReadAloudPlaybackService',
                'agent.runtime.AgentRuntimeService', 'agent.runtime.AgentExecutionService',
                'fork.tasks.AutomationMonitorService', 'fork.a2a.A2AInboundService',
                'agent.accessibility.AgentAccessibilityService', 'agent.device.AgentNotificationHistoryService'),
    'provider': ('agent.accessibility.AgentAccessibilityHealthProvider',),
    'receiver': ('fork.tasks.AutomationSystemReceiver',),
}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def check_manifest(root, *, packaged=False):
    # Resolve the Gradle placeholder only in source; it must not survive APK packaging.
    def attr(node, key):
        value = node.get(A + key, '')
        return value if packaged else value.replace('${applicationId}', APP)

    app = root.find('application')
    require(app is not None and attr(app, 'name') == NS + '.NexoApp', 'Expected Nexo application class')
    if packaged:
        require(root.get('package') == APP, f'Expected APK package {APP}')
    else:
        require(attr(app, 'label') == '@string/app_name', 'Application label must use app_name')
    require(app.find('activity-alias') is None, 'Activity aliases are not allowed')
    require(all(attr(node, 'name') != NS + '.agent.workflow.NotebookRecordingService' for node in app),
            'Retired NotebookRecordingService must stay unregistered')
    for route in app.findall('.//intent-filter/data'):
        require(attr(route, 'scheme') not in {'eta', 'nexa', 'nexus'}, 'Legacy URI scheme in manifest')
    for node in root.iter():
        for key, value in node.attrib.items():
            if key.startswith(A) and key[len(A):] in {'name', 'authorities', 'permission', 'readPermission',
                                                      'writePermission', 'process', 'taskAffinity', 'targetActivity'}:
                require(not re.search(LEGACY, value), f'Legacy Android identifier: {value}')

    permission = APP + '.permission.CONTROL_ACCESSIBILITY_PROTECTION'
    require(any(attr(n, 'name') == permission and attr(n, 'protectionLevel') in ('signature', '0x2', '2')
                for n in root.findall('permission')), 'Missing Nexo signature permission')
    require(any(attr(n, 'name') == permission for n in root.findall('uses-permission')), 'Missing Nexo permission use')
    for node in app:
        if node.tag in COMPONENTS:
            name = attr(node, 'name')
            if name.startswith(('io.github.mangi.', 'io.github.zhh_lgtm.')) or '.' not in name or name.startswith('.'):
                require(name.startswith(NS + '.'), f'Owned component outside Nexo namespace: {name}')
    owned = {}
    for tag, names in COMPONENTS.items():
        for name in names:
            matches = [n for n in app.findall(tag) if attr(n, 'name') == NS + '.' + name]
            require(len(matches) == 1, f'Expected exactly one {tag}: {NS}.{name}')
            owned[name] = matches[0]
    launcher = owned['ui.MainActivity']
    require(attr(launcher, 'exported') == 'true' and any(
        any(attr(n, 'name') == 'android.intent.action.MAIN' for n in f.findall('action')) and
        any(attr(n, 'name') == 'android.intent.category.LAUNCHER' for n in f.findall('category'))
        for f in launcher.findall('intent-filter')), 'Nexo main activity is not the launcher')
    require(any(attr(n, 'name') == 'androidx.core.content.FileProvider' and attr(n, 'authorities') == APP + '.files'
                for n in app.findall('provider')), 'Missing AndroidX FileProvider with Nexo authority')
    sandbox = owned['agent.plugin2.Plugin2SandboxService']
    require(attr(sandbox, 'exported') == 'false' and attr(sandbox, 'isolatedProcess') == 'true'
            and re.fullmatch(r':[a-zA-Z0-9_]+', attr(sandbox, 'process')), 'Sandbox must be private, isolated and in a separate process')
    require(attr(owned['agent.accessibility.AgentAccessibilityService'], 'permission') ==
            'android.permission.BIND_ACCESSIBILITY_SERVICE', 'Missing accessibility binding permission')
    require(attr(owned['agent.accessibility.AgentAccessibilityHealthProvider'], 'authorities') == APP + '.accessibility.health',
            'Wrong accessibility health authority')
    for name, expected in {
        'agent.capability.CapabilityOAuthCallbackActivity': ('nexo', 'capability-oauth', '/callback'),
        'agent.mcp.McpOAuthCallbackActivity': ('io.github.nexo.app', 'oauth', '/mcp'),
    }.items():
        callback = owned[name]
        require(attr(callback, 'exported') == 'true', f'{name}: OAuth activity is not exported')
        filters = callback.findall('intent-filter')
        routes = [(attr(n, 'scheme'), attr(n, 'host'), attr(n, 'path')) for f in filters for n in f.findall('data')]
        require(routes == [expected], f'{name}: wrong or additional OAuth redirect URI')
        require(any(f.find('data') is not None and
                    any(attr(n, 'name') == 'android.intent.action.VIEW' for n in f.findall('action')) and
                    {'android.intent.category.DEFAULT', 'android.intent.category.BROWSABLE'} <=
                    {attr(n, 'name') for n in f.findall('category')} for f in filters),
                f'{name}: OAuth route is not browsable')


def text(path):
    return path.read_text(encoding='utf-8-sig')


def check_display_text(value, location):
    # Product copy may include other proper nouns (for example a model ID); the app must
    # not call itself by an earlier name. Resource XML contains no such third-party entries.
    require(not re.search(r'(?<![A-Za-z])(?:eta|nexa|nexus)(?![A-Za-z])', value, re.I),
            f'Legacy name in display resource: {location}')


def check_outgoing_const(source, key, expected, location):
    pattern = rf'^\s*(?:(?:private|internal)\s+)?const val {re.escape(key)}(?:\s*:\s*String)?\s*=\s*"([^"]+)"'
    require(re.findall(pattern + r'\s*$', source, re.M) == [expected],
            f'{location}: outgoing {key} must be {expected}')


def check_source(root):
    main = root / 'app/src/main'
    gradle = text(root / 'app/build.gradle.kts')
    for key, value in [('applicationId', APP), ('namespace', NS)]:
        require(re.findall(rf'^\s*{key}\s*=\s*"([^"]+)"', gradle, re.M) == [value], f'Expected {key} = {value}')
    require(re.search(r'^\s*output\.outputFileName\.set\(output\.versionName\.map \{ "Nexo-v\$it\.apk" \}\)', gradle, re.M),
            'Wrong APK output filename template')
    check_manifest(ET.parse(main / 'AndroidManifest.xml').getroot())
    for folder in ('values', 'values-b+zh+Hans', 'values-b+zh+Hant'):
        labels = ET.parse(main / 'res' / folder / 'strings.xml').findall("string[@name='app_name']")
        require([n.text for n in labels] == ['Nexo'], f'{folder}: expected Nexo app_name')
    for folder in ('values', 'values-b+zh+Hans', 'values-b+zh+Hant'):
        for file in (main / 'res' / folder).glob('*.xml'):
            for node in ET.parse(file).getroot():
                if node.tag in ('string', 'plurals', 'string-array') and node.get('translatable') != 'false':
                    check_display_text(''.join(node.itertext()), f'{file.name}/{node.get("name")}')
    locales = ET.parse(main / 'res/xml/locales_config.xml').findall('locale')
    require(sorted(n.get(A + 'name', '') for n in locales) == ['en', 'zh-Hans', 'zh-Hant'], 'Wrong supported locales')
    for xml, attributes in {
        'voice_interaction_service': {'recognitionService': 'agent.voice.NexoRecognitionService',
                                      'sessionService': 'agent.voice.NexoVoiceInteractionSessionService',
                                      'settingsActivity': 'ui.MainActivity'},
    }.items():
        node = ET.parse(main / 'res/xml' / (xml + '.xml')).getroot()
        for key, component in attributes.items():
            require(node.get(A + key) == NS + '.' + component, f'{xml}: wrong {key}')
    for path in (root / 'app/src').rglob('*'):
        if path.suffix in {'.kt', '.java'}:
            require(not re.search(r'^\s*package\s+' + LEGACY, text(path), re.M), f'Legacy shim namespace: {path}')
    require(text(main / 'resources/META-INF/xposed/java_init.list').strip() == NS + '.ModuleMain', 'Wrong Xposed entry point')
    product = root / 'kernel-api/src/main/kotlin/io/github/zhh_lgtm/nexo/kernel/api/NexoProduct.kt'
    require(re.search(r'^\s*const val APPLICATION_ID(?:\s*:\s*String)?\s*=\s*"' + re.escape(APP) + '"', text(product), re.M),
            'Exported product ID does not match Android applicationId')
    check_outgoing_identifiers(root)


def check_outgoing_identifiers(root):
    # Check the current writer declarations, keeping import-only legacy formats independent.
    def source(module, filename):
        return text(root / module / 'src/main/kotlin/io/github/mangi/nexo' / filename)

    options = source('backup-store', 'data/repository/NexoBackupOptions.kt')
    suffix = (r'^\s*enum class NexoBackupFormat\s*\(\s*val suffix\s*:\s*String\s*,[^)]*\)\s*\{'
              r'[^}]*?^\s*FULL\s*\(\s*"([^"]+)"\s*,')
    require(re.findall(suffix, options, re.M) == ['.nexo-backup'],
            'NexoBackupOptions.kt: outgoing FULL suffix must be .nexo-backup')
    full_backup_source = source('app', 'data/repository/NexoFullBackupArchive.kt')
    require(re.search(r'^\s*(?:(?:private|internal)\s+)?const val FORMAT(?:\s*:\s*String)?\s*=\s*SWITCH_BACKUP_FORMAT\s*$',
                      full_backup_source, re.M),
            'data/repository/NexoFullBackupArchive.kt: outgoing FORMAT must delegate to SWITCH_BACKUP_FORMAT')
    for (module, filename), constants in {
        ('backup-store', 'application/backup/SwitchPhoneBackupManifest.kt'): {
            'SWITCH_BACKUP_FORMAT': 'nexo-switch-backup',
            'SWITCH_MANIFEST_ENTRY': 'manifest.json',
        },
        ('backup-store', 'data/repository/NexoBackupDocument.kt'): {'FORMAT': 'nexo-backup'},
        ('agent-mcp', 'agent/capability/McpPortableCodec.kt'): {'SCHEMA': 'nexo-mcp-connections/v1'},
        ('agent-capability', 'agent/capability/SkillCatalogParser.kt'): {'SCHEMA': 'nexo-skill-catalog/v1'},
        ('agent-a2a', 'fork/a2a/A2APairingCode.kt'): {'PREFIX': 'nexo-a2a://pair?payload='},
        ('agent-capability', 'agent/capability/ApiConnectorModels.kt'): {
            'REDIRECT_URI': 'nexo://capability-oauth/callback',
        },
        ('agent-mcp', 'agent/mcp/McpOAuthClient.kt'): {
            'NEXO_MCP_OAUTH_REDIRECT_URI': 'io.github.nexo.app://oauth/mcp',
        },
    }.items():
        declaration = source(module, filename)
        for key, expected in constants.items():
            check_outgoing_const(declaration, key, expected, f'{module}/{filename}')


def check_apk(root, filename, badging):
    check_manifest(root, packaged=True)
    version = root.get(A + 'versionName')
    require(version and filename == f'Nexo-v{version}.apk', 'APK filename must match its Nexo versionName')
    lines = set(badging.splitlines())
    for suffix in ('', '-zh-Hans', '-zh-Hant'):
        require(f"application-label{suffix}:'Nexo'" in lines, f'Wrong or missing packaged application-label{suffix}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', nargs=3, metavar=('APK', 'MANIFEST_XML', 'BADGING_TXT'),
                        help='check APK basename against its apkanalyzer manifest print and aapt2 dump badging output')
    args = parser.parse_args()
    try:
        if args.apk:
            apk, manifest, badging = map(Path, args.apk)
            check_apk(ET.parse(manifest).getroot(), apk.name, text(badging))
        else:
            check_source(ROOT)
    except (ValueError, OSError, ET.ParseError) as exc:
        parser.exit(1, f'Nexo identity verification failed: {exc}\n')
    print('Nexo identity verification passed')


if __name__ == '__main__':
    main()
