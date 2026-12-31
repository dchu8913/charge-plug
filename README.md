# 手机充电插座（Charge Plug）

安卓 App：用米家智能插座控制手机充电，充到高阈值自动断电、掉到低阈值自动
开电，并且**在外不碰家里插座**。纯 Java、无 AndroidX、无第三方运行时依赖，
APK 约 90 KB。

## 功能

- **方案 B 自动充电**：在家点「开始充电」或插上充电线自动武装，充到高阈值
  （默认 80%）断电待机，掉到低阈值（默认 20%）再开电，阈值可调；
  武装会话 12 小时过期自动解除。
- **App 内扫码登录**：点「扫码登录米家」生成二维码，用米家 App 扫一扫确认，
  列出账号下设备选充电插座，配置自动加密保存。不用电脑、不用输密码。
  备用方式保留：粘贴/文件导入电脑工具生成的配置、手动填 IP+Token。
- **双通道控制**：局域网 miIO 直连优先（UDP 54321，siid=2/piid=1，开关后
  回读确认）；手机 WiFi 关时走小米云（移动数据可用）。云凭据过期时界面会
  明确提示重新扫码登录。
- **首次使用引导**：界面顶部清单按真实状态打勾（扫码选插座 → 设为家里 →
  通知 → 定位始终允许 → 电池白名单/自启动）。

## 完整在家规则

目标：在家掉到低电量一定能充，在外不碰家里插座。

在家证据（任一成立即判在家）：局域网能连通插座；当前连接家里 WiFi
（SSID/BSSID 匹配）；WiFi 扫描扫到家里路由器（手机 WiFi 关、系统
「Wi-Fi 扫描」开时可用）；定位在家里半径约 200 米内。

- 武装只在家证据成立时发生，无法确认在家时不武装并说明原因。
- 低电量：判在家时即使未武装也自动武装并开电（到家补触发）；在家会话
  有效且无离家证据时，即使 WiFi 关了很久也允许云开电；确认离家不开电
  并解除武装。
- 高电量关电只限在家会话；在外充电不自动武装、充到高阈值不关家里插座。
- 离家判断要强证据（定位明确在外，或多次扫描不到路由器且定位在外）；
  单次扫描失败/定位不可用只降级为「未确认」，不误解除。
- 武装期间每 15 分钟离家检查；所有判断与决定写日志。

## 支持的插座

目前只支持**米家智能插座 3（cuco.plug.v3）**，扫码选设备时其它型号会标
「不支持」。欢迎 PR 适配其它 miIO/MIoT 插座（开关属性 siid/piid 不同）。

## 权限与隐私

- 通知：前台服务常驻通知与异常提醒。
- 定位（含后台「始终允许」）：只在本机用于判断是否在家，不上传。
  不给后台定位也能用，但 WiFi 关时离家判断会延迟。
- WiFi 状态/扫描：识别家里路由器。
- 电池白名单/自启动：防系统杀后台导致自动开关电失效。
- 扫码登录凭据（serviceToken、ssecurity、插座 Token）只存本机，
  经 Android Keystore AES-GCM 加密；日志不记录任何凭据。
  本应用不收集、不上传任何数据；网络请求只发往小米官方域名。

## 已知边界

- 小米云凭据会过期，过期后需重新扫码登录（界面有提示，局域网通道不受影响）。
- 扫码登录与云控制走小米非公开接口，小米改接口时可能失效；局域网通道
  是本地协议，相对稳定。
- 后台定位未开或系统 Wi-Fi 扫描关时，离家检测可能延迟到下一个判断点；
  在家会话云开电不受影响。
- 插座必须在线、充电线插在该插座的充电器上；App 被强行停止后不会工作。
- 首次手动开/关测试建议在家有人时做，确认通道无误再开自动武装。

## 构建

需要 JDK 17 与 Android SDK（platform android-35、build-tools 35.0.0）。
无 Gradle，手动工具链 aapt2 → javac → d8 → zipalign → apksigner：

```powershell
powershell -ExecutionPolicy Bypass -File build.ps1
# 产物 outputs/chargeplug-v1.2.apk（debug 签名，首次自动生成 debug.keystore）
```

逻辑自检（桌面 JVM，无需安卓）：

```bash
javac -encoding UTF-8 -d out \
  app/src/com/chudu/chargeplug/HomeLogic.java \
  app/src/com/chudu/chargeplug/LoginLogic.java \
  tests/LogicSelfTest.java
java -cp out com.chudu.chargeplug.LogicSelfTest
```

## pc-tool（备用）

`pc-tool/` 是电脑端扫码生成配置文本的工具（App 内扫码已可替代它）。
依赖 Python 3 + `requests` + `pycryptodome`，运行 `run.cmd` 或
`python make_config.py`。生成的 `chargeplug-config.txt` 含登录凭据，
等同密码，导入 App 后请删除，切勿提交到仓库。

## 第三方代码与许可证

小米扫码登录与云 API 签名逻辑改编自 Piotr Machowski 的 MIT 许可证项目
Xiaomi-cloud-tokens-extractor，见 `THIRD_PARTY_NOTICES.txt`。
本项目以 MIT 许可证开源，见 `LICENSE`。本项目与小米公司无关，
「米家」为其商标。

> 仓库说明：本仓库只包含文本源码。各密度 `app/res/mipmap-*/ic_launcher.png` 未入库：图标为自适应矢量图标（`mipmap-anydpi-v26/` + `drawable/ic_launcher_*.xml`），minSdk 26 无需 PNG 兜底，`build.ps1` 可直接构建。
