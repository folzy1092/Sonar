"""Send an approved completion report from stdin. See docs/API.md for configuration."""
import argparse
import http.client
import json
import os
import sys


def main():
    parser = argparse.ArgumentParser(description="Отправить итог работы в Sonar. Текст читается из stdin.")
    parser.add_argument("--target", choices=["log", "owner", "group"], required=True)
    parser.add_argument("--id", required=True, help="Уникальный ID задачи, при повторе оставить прежним")
    parser.add_argument("--agent", default="Sonar")
    args = parser.parse_args()
    token = os.getenv("SONAR_AGENT_REPORT_TOKEN", "").strip()
    if len(token) < 32:
        parser.error("Не задан SONAR_AGENT_REPORT_TOKEN длиной от 32 символов")
    raw = sys.stdin.read(3002)
    text = raw.strip()
    if len(raw) == 3002 or not 1 <= len(text) <= 3000:
        parser.error("Нужен отчёт длиной от 1 до 3000 символов")
    data = json.dumps({**vars(args), "text": text}, ensure_ascii=False).encode()
    if token.encode() in data:
        parser.error("Убери ключ из отчёта")
    conn = http.client.HTTPSConnection("try-sonar.ru", timeout=18)
    try:
        conn.request("POST", "/api/agent-reports", body=data,
                     headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        response = conn.getresponse()
        if response.status != 200:
            sys.exit(f"HTTP {response.status}. Отправка не подтверждена. Сохрани прежний ID при повторе.")
        result = json.loads(response.read(1024))
        if not isinstance(result, dict) or result.get("ok") is not True or result.get("target") != args.target:
            sys.exit("Сервер не подтвердил отправку.")
        print("Уже отправлено" if result.get("duplicate") else "Отправлено")
    except (OSError, ValueError, http.client.HTTPException):
        sys.exit("Не удалось подтвердить доставку. Сохрани прежний ID при повторе.")
    finally:
        conn.close()


if __name__ == "__main__":
    main()
