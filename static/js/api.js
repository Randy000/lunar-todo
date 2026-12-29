// fetch 包一层：401 回登录页；出错抛带中文说明的 Error（服务端回的 error / message）。
export class ApiError extends Error {
  constructor(message, status) { super(message); this.status = status; }
}

export async function api(method, path, body) {
  let res;
  try {
    res = await fetch(path, {
      method,
      credentials: 'same-origin',
      headers: body === undefined ? {} : {'Content-Type': 'application/json'},
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  } catch {
    throw new ApiError('网络不通，没保存上', 0);
  }
  return handle(res);
}

// 首屏数据：index.html 头里已经先发出去了（跟下载脚本同时跑），接着用那一个；没有或网络错就现发一次
export async function bootstrap() {
  const early = window.__boot;
  window.__boot = null;
  const res = early && await early;
  return res ? handle(res) : api('GET', '/api/bootstrap');
}

async function handle(res) {
  if (res.status === 401) {
    location.href = '/login.html';
    throw new ApiError('登录过期了', 401);
  }
  let data = null;
  try { data = await res.json(); } catch { /* 空 body */ }
  if (!res.ok) throw new ApiError((data && (data.error || data.message)) || `出错了（${res.status}）`, res.status);
  return data;
}
