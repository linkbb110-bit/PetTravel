const sessionKey = 'pettravel.session';

export function currentSession() {
    try {
        const stored = JSON.parse(sessionStorage.getItem(sessionKey));
        return stored && typeof stored.token === 'string' && typeof stored.username === 'string' ? stored : null;
    } catch {
        return null;
    }
}

export function saveSession(session) {
    if (session) sessionStorage.setItem(sessionKey, JSON.stringify(session));
    else sessionStorage.removeItem(sessionKey);
}

// MyBatis emits 64-bit IDs as JSON numbers. Preserve their exact digits before coercion.
export function decodeResponse(source) {
    const tokens = /"(?:[^"\\]|\\[\s\S])*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g;
    return JSON.parse(source.replace(tokens, token => /^-?\d{16,}$/.test(token) ? JSON.stringify(token) : token));
}

export async function request(path, { method = 'GET', body, session, signal, idempotencyKey } = {}) {
    const headers = { Accept: 'application/json' };
    const multipart = body instanceof FormData;
    if (session) headers.Authorization = 'Bearer ' + session.token;
    if (body !== undefined && !multipart) headers['Content-Type'] = 'application/json';
    if (idempotencyKey) headers['Idempotency-Key'] = idempotencyKey;
    let response;
    try {
        response = await fetch('/api/' + path, {
            method,
            headers,
            body: body === undefined || multipart ? body : JSON.stringify(body),
            cache: 'no-store',
            signal
        });
    } catch (error) {
        if (error.name === 'AbortError') throw error;
        throw new Error('无法连接 PetTravel，请检查后端是否正在运行。');
    }
    const result = await response.text().then(decodeResponse).catch(() => null);
    if (response.ok && result?.code === 0) return result.data;
    if (session && (response.status === 401 || result?.code === 40302) &&
        currentSession()?.token === session.token) {
        saveSession(null);
        window.dispatchEvent(new Event('sessionexpired'));
    }
    throw new Error(result?.message || '服务暂时不可用 (' + response.status + ')，请稍后重试。');
}
