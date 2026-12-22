"""
ClipSync - writes clipsync/ui/text.py, the settings window's text.

    python gen_ui_text.py

The Android app's strings.xml is the source for every string the two platforms share, so the
wording is changed there and this is run again; the Windows-only strings are in WINDOWS below.
"""
import html
import os
import re

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..')
RES = os.path.join(ROOT, 'android', 'app', 'src', 'main', 'res')

ANDROID_KEYS = """
section_quick_pair pair_button pair_summary first_run_join_existing
section_sync_service setting_port setting_key psk_show psk_generate psk_replace_title
settings_psk_replace_body psk_replace_ok psk_rotate psk_rotate_title settings_psk_rotate_body
section_connect_devices switch_discovery switch_direct direct_help peer_add peer_remove
peer_duplicate peer_empty peer_empty_last paths_none
section_limits setting_text_kb setting_file_mb setting_file_mb_local setting_files switch_relay_opt_out
relay_opt_out_help section_files setting_path setting_keep_hours setting_keep_hours_help
keep_hours_none setting_keep_mb setting_keep_mb_help keep_mb_none
action_apply action_revert settings_unapplied snack_applied snack_save_failed
problem_required problem_whole_number problem_range problem_psk_length problem_psk_hex
problem_lan_below_internet
problem_scheme problem_interface problem_port_in_address problem_host_too_long problem_bad_host
pair_no_key pair_offer_title pair_code_placeholder pair_opening pair_waiting_for pair_offer_gave
pair_offer_over pair_expired pair_burned pair_cannot_open pair_wrong_code pair_unreachable
pair_join_title pair_other_version pair_searching pair_none_found pair_search_again pair_pick pair_enter_code
pair_code_hint pair_code_length pair_connect pair_cancel pair_checking pair_join_done pair_close
pair_ask_give_title pair_ask_detail pair_ask_yes pair_ask_refuse pair_offer_hint
pair_turned_discovery_on
""".split()

# Windows-only strings, as signed off.
WINDOWS = {
    'ok': ('OK', '确定'),
    'win_title': ('ClipSync settings', 'ClipSync 设置'),
    'start_delay': ('Connection delay after logon (seconds)', '登录后延迟连接（秒）'),
    'start_delay_help': ('Use when the DDNS record is published only after logon', '用于等待登录后才发布的 DDNS 记录'),
    'start_delay_none': ('None', '不延迟'),
    'path_help': ('Enter an absolute path, or a relative path that starts from the current folder',
                  '填写绝对路径或以当前文件夹为起点的相对路径'),
    'problem_path_invalid': ('Not a valid folder path', '不是有效的文件夹路径'),
    'problem_path_chars': ('Remove these characters: {0}', '请删除这些字符：{0}'),
    'applied_no_task': ('Saved and applied; run install.ps1 to start ClipSync at logon',
                        '已保存并应用；运行 install.ps1 后可在登录时自动启动'),
    'restart_failed_title': ('Saved, but the service did not restart', '已保存，但服务未能重启'),
    'restart_failed_body': ('{0}\n\nThe new settings take effect at the next logon.', '{0}\n\n新设置将在下次登录时生效。'),
    'firewall_title': ('The firewall still allows the old port', '防火墙仍放行旧端口'),
    'firewall_body': ('Port changed from {0} to {1}, but the firewall rules could not be updated:\n\n{2}\n\n'
                      'Run install.ps1 to fix them.',
                      '端口已从 {0} 改为 {1}，但防火墙规则未能更新：\n\n{2}\n\n运行 install.ps1 即可修复。'),
    'acl_failed': ('Could not restrict access to config.json: {0}', '未能限制 config.json 的访问权限：{0}'),
    'read_failed_title': ('Could not read the settings', '无法读取设置'),
    'read_failed_body': ('{0}: {1}\n\nShowing the defaults. Applying overwrites the file.',
                         '{0}：{1}\n\n当前显示默认值，应用后将覆盖该文件。'),
    'read_denied_body': ('{0}: {1}\n\nShowing the defaults.', '{0}：{1}\n\n当前显示默认值。'),
    'no_config_yet': ('No settings file yet; Apply creates config.json', '尚无设置文件，应用后将创建 config.json'),
    'replace_pc_key_title': ('Replace this PC\'s key?', '替换本机密钥？'),
    'replace_pc_key_body': ('Devices that keep the old key stop connecting to this PC', '仍使用旧密钥的设备将无法连接本机'),
}


def load(lang_dir):
    text = open(os.path.join(RES, lang_dir, 'strings.xml'), encoding='utf-8').read()
    out = {}
    for name, value in re.findall(r'<string name="([^"]+)"[^>]*>(.*?)</string>', text, re.S):
        value = value.strip()
        value = value.replace('\\\'', '\'').replace('\\"', '"').replace('\\n', '\n')
        value = html.unescape(value)
        value = re.sub(r'%(\d+)\$[sd]', lambda m: '{%d}' % (int(m.group(1)) - 1), value)
        out[name] = value
    return out


def quoted(text: str) -> str:
    """repr, but always in single quotes, as every string in the package is written."""
    return '\'' + repr('"' + text)[2:]


en, zh = load('values'), load('values-zh-rCN')
lines = [
    '"""',
    'ClipSync - the settings window\'s text, in English and Simplified Chinese.',
    '',
    'Written by gen_ui_text.py; change the wording there or in the Android strings.xml, not here.',
    '',
    'The keys and wording come from the Android app\'s strings.xml wherever the two platforms show the',
    'same thing, so one product reads the same on both; the keys without an Android counterpart are',
    'the Windows-only ones. Placeholders are str.format fields, {0} for Android\'s %1$s.',
    '',
    'The language follows the Windows display language: Chinese for any Chinese UI language,',
    'English for everything else, the same fallback Android applies.',
    '"""',
    'import ctypes',
    '',
    '',
    'def _chinese() -> bool:',
    '    try:',
    '        return ctypes.windll.kernel32.GetUserDefaultUILanguage() & 0x3FF == 0x04   # LANG_CHINESE',
    '    except (AttributeError, OSError):',
    '        return False',
    '',
    '',
    'CHINESE = _chinese()',
    '',
    '_TEXT = {',
]
for key in ANDROID_KEYS:
    assert key in en, key
    # A string marked translatable="false" exists only in values/, and means the same in both.
    lines.append('    %r: (%s, %s),' % (key, quoted(en[key]), quoted(zh.get(key, en[key]))))
for key, (e, z) in WINDOWS.items():
    lines.append('    %r: (%s, %s),' % (key, quoted(e), quoted(z)))
lines += [
    '}',
    '',
    '',
    'def t(key: str, *args) -> str:',
    '    """The text for `key` in the display language, with `args` filled into its placeholders."""',
    '    text = _TEXT[key][1 if CHINESE else 0]',
    '    return text.format(*args) if args else text',
    '',
]
open(os.path.join(ROOT, 'windows', 'clipsync', 'ui', 'text.py'), 'w', encoding='utf-8', newline='\n').write('\n'.join(lines))
print(len(ANDROID_KEYS), 'android keys,', len(WINDOWS), 'windows keys')
