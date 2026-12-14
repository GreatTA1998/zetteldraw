/** Boox's HttpURLConnection as synchronous XHR; the engine worker may block. */
let last: XMLHttpRequest | null = null;

export const http = {
  send(method: string, url: string, headers: string, body: Int8Array | null, timeout: number): number {
    const xhr = new XMLHttpRequest();
    xhr.open(method, url, false);
    xhr.responseType = "arraybuffer";
    const lines = headers.split("\n");
    for (let i = 0; i + 1 < lines.length; i += 2) xhr.setRequestHeader(lines[i], lines[i + 1]);
    if (timeout > 0) xhr.timeout = timeout;
    try {
      xhr.send(body ? new Uint8Array(body.buffer as ArrayBuffer, body.byteOffset, body.byteLength) : null);
    } catch {
      last = null;
      return 0;
    }
    last = xhr;
    return xhr.status;
  },
  body(): Int8Array {
    return new Int8Array((last?.response as ArrayBuffer | null) ?? new ArrayBuffer(0));
  },
  header(name: string): string | null {
    return last?.getResponseHeader(name) ?? null;
  },
};
