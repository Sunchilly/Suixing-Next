# 安全与凭证规范

## 红线（不可违反）

1. **APK 永不内置数字钥匙**。早期版本曾出现 `assets/chan_key.txt` 明文 `CHANVK1`，等于「分享 APK = 交出车钥匙」，已物理删除；Gradle 打包与 `.gitignore` 均排除 `chan_key*` / `*.vk1` / `session_seed.json`。钥匙只能通过云端签名通道签发下载到本机，并存入 Android Keystore AES-GCM 加密存储。
2. **任何凭证不入库**：账号 token、refresh_token、手机号、控车码 PIN、`CHANVK1` 钥匙串、真实车况快照、`*.sxkey` 许可、`*.jks` 签名密钥、`.env`。
3. **运行必需件与凭证分开对待**：`local/native/libs/` 的原生库、`local/native/assets/` 的两份许可材料以中性文件名入库（`*.so` / `*.sxkey`），构建时由 `tools\prepare-assets.ps1` 复制并按库内置文件名（`*.cywall`）放进打包目录，保证 clone 后即可构建；签名密钥（`local/signing/`）、接口凭据（`local/keys/`、`assets/appkeys.json`）与 SDK 一律不入库。原生二进制按约定只对外暴露门面类。

## Git 防线

`.gitignore` 已忽略整个 `local/` 与上述全部文件类型。提交前执行：

```powershell
git add -A
# 检查暂存区是否含敏感文件名
git diff --cached --name-only | Select-String -Pattern 'chan_key|\.vk1|\.jks|\.cywall|session\.json|carstatus_raw|local/'
# 检查内容
git grep -nE 'CHANVK1:[A-Za-z0-9]|access_token|client_secret' --cached
```

若命中，立刻 `git reset HEAD <file>` 并加入 `.gitignore`，不要提交后靠后续 commit 删除（历史里仍会残留）。

## 已做的防护

- `AndroidManifest.xml`：`allowBackup="false"`、`usesCleartextTraffic="false"`；蓝牙扫描**不声明** `neverForLocation`（一旦声明，Android 12+ 会把车机那类广播从扫描结果里滤掉），改由 `ACCESS_FINE_LOCATION` 与运行时授权兜底，并在权限被拒后给出设置入口。
- 应用内不含任何 WebView 页面与本地 HTTP 服务；早期联调用的可选本地服务已随原生 UI 改造移除。
- 登录页品牌中性化为「随行」，仅保留「请用长安汽车账号登录」账号归属提示。
- `BleEngine` 只把通过「本机数字钥匙双向认证 9000」的地址写入本地地址池，防止误存普通 BLE 设备或他人车辆地址；代码内无任何写死车机 MAC。

## 如已误发 APK 或误提交凭证

1. 立刻在车机「数字钥匙管理」吊销对应钥匙并重新云端签发。
2. 撤销/刷新账号 token 与控车码。
3. 若凭证进入 Git 历史，先改密/吊销（rotations 优先于清理历史），再按仓库策略重写历史并强制推送。
