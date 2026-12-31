"""Generate phone-app config text by Xiaomi QR login (local only).

Reuses xiaomi_cloud.py copied from the 08 project (see that file for
attribution). Lists cuco.plug.v3 plugs, lets the user pick the phone one,
writes Base64 config text to chargeplug-config.txt and copies it to the
Windows clipboard. The config contains credentials: treat it like a
password, import it into the phone app, then delete the file.
"""
import base64
import io
import json
import subprocess
import sys
import threading
import webbrowser
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from xiaomi_cloud import XiaomiQRLogin, XiaomiCloudError  # noqa: E402


def enlarge_qr(image: bytes) -> bytes:
    """Upscale the QR with nearest-neighbour and add a white quiet zone."""
    try:
        from PIL import Image
        img = Image.open(io.BytesIO(image)).convert("RGB")
        scale = max(1, 1200 // max(1, img.width))
        if scale > 1:
            img = img.resize((img.width * scale, img.height * scale),
                             Image.NEAREST)
        border = 60
        canvas = Image.new("RGB", (img.width + border * 2,
                                   img.height + border * 2), "white")
        canvas.paste(img, (border, border))
        out = io.BytesIO()
        canvas.save(out, format="PNG")
        return out.getvalue()
    except Exception:
        return image


def main() -> int:
    for attempt in range(1, 4):
        login = XiaomiQRLogin()
        try:
            print("正在生成小米登录二维码...")
            image = enlarge_qr(login.begin())
            qr_path = Path(__file__).resolve().parent / "login-qr.png"
            qr_path.write_bytes(image)
            print(f"二维码已保存到 {qr_path}，正在打开图片。")
            print("请用米家 App 首页右上角的扫一扫扫码并确认登录（约2分钟内有效）。")
            print("扫不上时把图片放大到全屏、调高屏幕亮度再试。")
            try:
                webbrowser.open(qr_path.as_uri())
            except Exception:
                pass
            cancel = threading.Event()
            try:
                login.wait(cancel)
            except XiaomiCloudError as e:
                if "过期" in str(e) and attempt < 3:
                    print("二维码已过期，自动重新生成...")
                    continue
                raise
            print("登录成功，正在读取设备列表...")
            devices = [d for d in login.devices("cn")
                       if d.get("model") == "cuco.plug.v3"]
            if not devices:
                print("账号下没有找到米家智能插座3（cuco.plug.v3）。")
                return 1
            print("\n找到以下插座，请选择手机充电用的那一个（不要选笔记本那个）：")
            for i, d in enumerate(devices, 1):
                did = d.get("did", "")
                print(f"  {i}. {d.get('name') or '未命名'}  "
                      f"IP={d.get('localip')}  did尾号={did[-4:] if did else '?'}")
            while True:
                choice = input("输入编号: ").strip()
                if choice.isdigit() and 1 <= int(choice) <= len(devices):
                    device = devices[int(choice) - 1]
                    break
                print("编号不对，请重新输入。")
            creds = login.credentials()
            config = {
                "name": device.get("name") or "米家智能插座3",
                "model": device.get("model"),
                "did": device.get("did", ""),
                "localip": device.get("localip", ""),
                "token": device.get("token", ""),
                "userId": creds["userId"],
                "ssecurity": creds["ssecurity"],
                "serviceToken": creds["serviceToken"],
                "region": "cn",
            }
            if not config["token"] or not config["localip"]:
                print("该设备没有取得 Token 或 IP，请确认用插座所属账号扫码后重试。")
                return 1
            text = base64.b64encode(
                json.dumps(config, ensure_ascii=False).encode("utf-8")
            ).decode("ascii")
            out = Path(__file__).resolve().parent / "chargeplug-config.txt"
            out.write_text(text, encoding="ascii")
            try:
                subprocess.run(["clip"], input=text.encode("utf-16le"),
                               check=True)
                print("\n配置文本已复制到电脑剪贴板，并写入 chargeplug-config.txt")
            except Exception:
                print("\n配置文本已写入 chargeplug-config.txt（剪贴板复制失败）")
            print("下一步：用 LocalSend 把文本或文件发到手机，在 App 里粘贴导入或从文件导入。")
            print("重要：配置含登录凭据，等同密码；导入成功后请删除 chargeplug-config.txt。")
            return 0
        except XiaomiCloudError as e:
            print(f"失败：{e}")
            return 1
        finally:
            login.close()
            qr = Path(__file__).resolve().parent / "login-qr.png"
            if qr.exists():
                qr.unlink()
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
