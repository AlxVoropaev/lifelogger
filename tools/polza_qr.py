"""Show a Polza.ai setup QR in the terminal without saving the API key."""
import getpass
import re
import sys

import qrcode


def main():
    if not sys.stdin.isatty() or not sys.stdout.isatty():
        sys.exit("Запустите генератор в интерактивном терминале.")
    key = getpass.getpass("Ключ Polza.ai (ввод скрыт): ").strip()
    if not re.fullmatch(r"[A-Za-z0-9._~-]{12,512}", key):
        sys.exit("Неверный формат ключа.")
    qr = qrcode.QRCode(border=4)
    qr.add_data("lifelogger:polza:v1:" + key)
    rows = qr.get_matrix()
    print("\033[?1049h", end="", flush=True)
    try:
        for i in range(0, len(rows), 2):
            lower = rows[i + 1] if i + 1 < len(rows) else [False] * len(rows[i])
            print("\033[30;47m" + "".join(
                ("█" if bottom else "▀") if top else ("▄" if bottom else " ")
                for top, bottom in zip(rows[i], lower)
            ) + "\033[0m")
        input("После сканирования нажмите Enter. ")
    finally:
        print("\033[?1049l", end="", flush=True)


if __name__ == "__main__":
    main()
