"""Telegram Bot API 薄封装：网站发验证码、机器人收发消息共用。

⚠️ 出错信息里绝不带 URL：URL 里有 token，requests 的异常字符串会把它原样印进日志。所以只留异常类名，并且 `from None`。
"""

import requests


class TgError(Exception):
    def __init__(self, code, desc):
        super().__init__(f"{code} {desc}")
        self.code = code
        self.desc = desc


class Bot:
    def __init__(self, token, timeout=15):
        self._url = f"https://api.telegram.org/bot{token}/"
        self._timeout = timeout
        self._s = requests.Session()

    def call(self, method, http_timeout=None, **params):
        try:
            r = self._s.post(self._url + method, json=params, timeout=http_timeout or self._timeout)
        except requests.RequestException as exc:
            raise TgError(0, f"网络错误 {type(exc).__name__}") from None
        try:
            data = r.json()
        except ValueError:
            raise TgError(r.status_code, "回的不是 JSON") from None
        if not data.get("ok"):
            raise TgError(data.get("error_code") or r.status_code, data.get("description", ""))
        return data.get("result")

    def send_message(self, chat_id, text, buttons=None):
        params = {"chat_id": chat_id, "text": text, "disable_web_page_preview": True}
        if buttons:
            params["reply_markup"] = {"inline_keyboard": buttons}
        return self.call("sendMessage", **params)

    def edit_message(self, chat_id, message_id, text, buttons=None):
        params = {"chat_id": chat_id, "message_id": message_id, "text": text, "disable_web_page_preview": True}
        if buttons:
            params["reply_markup"] = {"inline_keyboard": buttons}
        return self.call("editMessageText", **params)

    def answer_callback(self, callback_id, text=None):
        params = {"callback_query_id": callback_id}
        if text:
            params["text"] = text
        return self.call("answerCallbackQuery", **params)

    def get_updates(self, offset, timeout):
        # 只收消息：2026-11-20 起机器人不管提醒上的按钮（callback_query）
        return self.call("getUpdates", http_timeout=timeout + 15, offset=offset, timeout=timeout,
                         allowed_updates=["message"])

    def get_me(self, http_timeout=None):
        return self.call("getMe", http_timeout=http_timeout)

    def delete_webhook(self):
        return self.call("deleteWebhook")
