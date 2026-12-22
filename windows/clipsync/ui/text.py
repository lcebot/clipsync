"""
ClipSync - the settings window's text, in English and Simplified Chinese.

Written by gen_ui_text.py; change the wording there or in the Android strings.xml, not here.

The keys and wording come from the Android app's strings.xml wherever the two platforms show the
same thing, so one product reads the same on both; the keys without an Android counterpart are
the Windows-only ones. Placeholders are str.format fields, {0} for Android's %1$s.

The language follows the Windows display language: Chinese for any Chinese UI language,
English for everything else, the same fallback Android applies.
"""
import ctypes


def _chinese() -> bool:
    try:
        return ctypes.windll.kernel32.GetUserDefaultUILanguage() & 0x3FF == 0x04   # LANG_CHINESE
    except (AttributeError, OSError):
        return False


CHINESE = _chinese()

_TEXT = {
    'section_quick_pair': ('Quick pair', '快速配对'),
    'pair_button': ('Pair new devices', '配对新设备'),
    'pair_summary': ('Send the key to devices on this network', '向当前网络中的设备发送密钥'),
    'first_run_join_existing': ('Pair and get the existing key', '配对并获取已有密钥'),
    'section_sync_service': ('Sync service', '同步服务'),
    'setting_port': ('Port', '端口'),
    'setting_key': ('Key (64 hex digits)', '密钥（64 位十六进制数）'),
    'psk_show': ('Show key', '显示密钥'),
    'psk_generate': ('Generate a random key', '生成随机密钥'),
    'psk_replace_title': ('Generate a new random key?', '随机生成新密钥？'),
    'settings_psk_replace_body': ('Other devices keep the old key and cannot connect until they get the new one', '其他设备仍在使用旧密钥，换上新密钥前将无法连接'),
    'psk_replace_ok': ('Replace', '替换'),
    'psk_rotate': ('Rotate key automatically', '自动轮换密钥'),
    'psk_rotate_title': ('Automatic key rotation', '密钥自动轮换'),
    'settings_psk_rotate_body': ('Every 24 hours, a new key is generated and sent to the other devices, which lowers the risk from a leaked key. Once this is on, older keys stay valid for about a week for devices that already connected with them, and a device disconnected for longer has to be paired again.', '每隔 24 小时，设备会自动生成一个新密钥并发送给其他设备，从而降低密钥泄露带来的风险。开启后，旧密钥在约一周内对既有设备仍然有效，断线超过一周的设备则需要重新配对。'),
    'section_connect_devices': ('Connecting devices', '连接设备'),
    'switch_discovery': ('Local network discovery', '局域网发现'),
    'switch_direct': ('Direct connection by address', '通过地址直连'),
    'direct_help': ('Host names or IP addresses of other devices', '其他设备的主机名或 IP 地址'),
    'peer_add': ('Add address', '添加地址'),
    'peer_remove': ('Remove', '删除'),
    'peer_duplicate': ('Already listed above', '与上方地址重复'),
    'peer_empty': ('Enter a host name or IP address, or remove this row', '请输入主机名或 IP 地址，或删除此行'),
    'peer_empty_last': ('Enter a host name or IP address, or turn off {0}', '请输入主机名或 IP 地址，或关闭“{0}”'),
    'paths_none': ('Turn on at least one to reach other devices', '至少开启一项才能连接其他设备'),
    'section_limits': ('Limits per transfer', '单次传输限制'),
    'setting_text_kb': ('Text (KB)', '文本（KB）'),
    'setting_file_mb': ('File (MB)', '文件（MB）'),
    'setting_file_mb_local': ('File on LAN (MB)', '局域网文件（MB）'),
    'setting_files': ('Number of files', '文件数量'),
    'switch_relay_opt_out': ('Decline relay requests', '拒绝中继请求'),
    'relay_opt_out_help': ('This device does not relay clipboard sync for other devices', '本设备不作为中继辅助其他设备同步剪贴板'),
    'section_files': ('Receiving files', '接收文件'),
    'setting_path': ('Save location', '保存路径'),
    'setting_keep_hours': ('Retention period (hours)', '保留时长（小时）'),
    'setting_keep_hours_help': ('Leave blank to keep files forever', '留空为永久'),
    'keep_hours_none': ('Forever', '永久'),
    'setting_keep_mb': ('Maximum size (MB)', '容量上限（MB）'),
    'setting_keep_mb_help': ('Leave blank for no limit', '留空为不限'),
    'keep_mb_none': ('No limit', '不限'),
    'action_apply': ('Apply', '应用'),
    'action_revert': ('Revert', '还原'),
    'settings_unapplied': ('Unapplied changes', '有未应用的更改'),
    'snack_applied': ('Saved and applied', '已保存并应用'),
    'snack_save_failed': ('Save failed: {0}', '保存失败：{0}'),
    'problem_required': ('Required', '必填'),
    'problem_whole_number': ('Enter a whole number', '请输入整数'),
    'problem_range': ('Enter a number from {0} to {1}', '请输入 {0} 至 {1} 之间的数'),
    'problem_psk_length': ('Enter 64 hex digits ({0} entered)', '请输入 64 位十六进制数（已输入 {0} 位）'),
    'problem_psk_hex': ('Use only 0-9 and a-f', '只能包含 0-9 和 a-f'),
    'problem_lan_below_internet': ('Can\'t be less than the File limit ({0})', '不能小于文件上限（{0}）'),
    'problem_scheme': ('Enter just the host name or address, without http://', '只需输入主机名或地址，不带 http://'),
    'problem_interface': ('Remove the interface name, which only this device understands', '请删除接口名称，其他设备无法识别'),
    'problem_port_in_address': ('Remove the port, which has its own setting', '请删除端口，端口有单独的设置项'),
    'problem_host_too_long': ('Host name too long', '主机名过长'),
    'problem_bad_host': ('Not a valid host name or IP address', '主机名或 IP 地址无效'),
    'pair_no_key': ('No key to share yet; set one first', '尚未设置密钥，请先设置'),
    'pair_offer_title': ('Pair new devices', '配对新设备'),
    'pair_code_placeholder': ('114 514 191', '114 514 191'),
    'pair_opening': ('Getting ready', '正在准备'),
    'pair_waiting_for': ('Waiting for pairing requests, {0} s left', '等待配对请求，剩余 {0} 秒'),
    'pair_offer_gave': ('{0} has the key', '{0} 已获取密钥'),
    'pair_offer_over': ('Pairing complete; devices that got the key are connecting', '已完成配对，成功获取密钥的设备正在连接'),
    'pair_expired': ('The code expired before any device joined', '配对码已过期，没有设备加入'),
    'pair_burned': ('Too many wrong codes; this pairing has ended and can be started again', '配对码错误次数过多，本次配对已结束，可重新开始配对'),
    'pair_cannot_open': ('Could not start pairing: {0}', '无法启动配对：{0}'),
    'pair_wrong_code': ('Wrong code, or pairing has ended', '配对码错误或配对已结束'),
    'pair_unreachable': ('Could not reach the other device', '无法连接另一设备'),
    'pair_join_title': ('Pair with a device', '与已有设备配对'),
    'pair_other_version': ('Incompatible with the ClipSync version on the other device', '不兼容另一设备上的 ClipSync 版本'),
    'pair_searching': ('Looking for pairing services', '正在查找配对服务'),
    'pair_none_found': ('No pairing service found. Start pairing on the other device, with both on the same Wi-Fi.', '未发现配对服务。请检查另一设备是否成功发起了配对，并确保两个设备连接到同一 Wi-Fi。'),
    'pair_search_again': ('Look again', '重新查找'),
    'pair_pick': ('Choose the target device', '选择目标设备'),
    'pair_enter_code': ('Enter the code shown on {0}', '输入 {0} 上显示的配对码'),
    'pair_code_hint': ('9-digit code', '9 位配对码'),
    'pair_code_length': ('Enter all 9 digits', '请输入 9 位数字'),
    'pair_connect': ('Connect', '连接'),
    'pair_cancel': ('Cancel', '取消'),
    'pair_checking': ('Checking the code', '正在验证配对码'),
    'pair_join_done': ('Paired with {0}; the key is set and the service is restarting', '已与 {0} 配对，密钥已设置，服务正在重启'),
    'pair_close': ('Close', '关闭'),
    'pair_ask_give_title': ('Send the key to {0}?', '向 {0} 发送密钥？'),
    'pair_ask_detail': ('{0} ({1}) entered the right code. If this device is unfamiliar, decline.', '{0}（{1}）输入了正确的配对码。如果不认识此设备，请拒绝。'),
    'pair_ask_yes': ('Send', '发送'),
    'pair_ask_refuse': ('Decline', '拒绝'),
    'pair_offer_hint': ('In the setup guide on each new device, choose “Pair and get the existing key”, then enter the code below', '在各个新设备的设置向导中选择“配对并获取已有密钥”，然后输入下方的配对码'),
    'pair_turned_discovery_on': ('Local network discovery turned on for pairing', '为配对设备，已开启局域网发现'),
    'ok': ('OK', '确定'),
    'win_title': ('ClipSync settings', 'ClipSync 设置'),
    'start_delay': ('Connection delay after logon (seconds)', '登录后延迟连接（秒）'),
    'start_delay_help': ('Use when the DDNS record is published only after logon', '用于等待登录后才发布的 DDNS 记录'),
    'start_delay_none': ('None', '不延迟'),
    'path_help': ('Enter an absolute path, or a relative path that starts from the current folder', '填写绝对路径或以当前文件夹为起点的相对路径'),
    'problem_path_invalid': ('Not a valid folder path', '不是有效的文件夹路径'),
    'problem_path_chars': ('Remove these characters: {0}', '请删除这些字符：{0}'),
    'applied_no_task': ('Saved and applied; run install.ps1 to start ClipSync at logon', '已保存并应用；运行 install.ps1 后可在登录时自动启动'),
    'restart_failed_title': ('Saved, but the service did not restart', '已保存，但服务未能重启'),
    'restart_failed_body': ('{0}\n\nThe new settings take effect at the next logon.', '{0}\n\n新设置将在下次登录时生效。'),
    'firewall_title': ('The firewall still allows the old port', '防火墙仍放行旧端口'),
    'firewall_body': ('Port changed from {0} to {1}, but the firewall rules could not be updated:\n\n{2}\n\nRun install.ps1 to fix them.', '端口已从 {0} 改为 {1}，但防火墙规则未能更新：\n\n{2}\n\n运行 install.ps1 即可修复。'),
    'acl_failed': ('Could not restrict access to config.json: {0}', '未能限制 config.json 的访问权限：{0}'),
    'read_failed_title': ('Could not read the settings', '无法读取设置'),
    'read_failed_body': ('{0}: {1}\n\nShowing the defaults. Applying overwrites the file.', '{0}：{1}\n\n当前显示默认值，应用后将覆盖该文件。'),
    'read_denied_body': ('{0}: {1}\n\nShowing the defaults.', '{0}：{1}\n\n当前显示默认值。'),
    'no_config_yet': ('No settings file yet; Apply creates config.json', '尚无设置文件，应用后将创建 config.json'),
    'replace_pc_key_title': ('Replace this PC\'s key?', '替换本机密钥？'),
    'replace_pc_key_body': ('Devices that keep the old key stop connecting to this PC', '仍使用旧密钥的设备将无法连接本机'),
}


def t(key: str, *args) -> str:
    """The text for `key` in the display language, with `args` filled into its placeholders."""
    text = _TEXT[key][1 if CHINESE else 0]
    return text.format(*args) if args else text
