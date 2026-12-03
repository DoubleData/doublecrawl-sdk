import { createServer, type IncomingHttpHeaders } from 'node:http';
import type { AddressInfo } from 'node:net';

export interface Received {
  method: string;
  path: string;
  headers: IncomingHttpHeaders;
  body: Buffer;
}

export interface Reply {
  status: number;
  headers?: [string, string][];
  body?: string | Uint8Array;
  /** Waits this long before answering; `Infinity` never answers. */
  delayMs?: number;
  /** Sends the headers and body, then drops the connection before the chunked body ends. */
  breakOff?: boolean;
}

export interface FakeServer {
  url: string;
  received: Received[];
  /** Queues replies; the last one keeps answering once the others are used. */
  reply(...replies: Reply[]): void;
  close(): Promise<void>;
}

export async function startFakeServer(): Promise<FakeServer> {
  let queue: Reply[] = [{ status: 500 }];
  const received: Received[] = [];
  const server = createServer(async (req, res) => {
    const chunks: Buffer[] = [];
    for await (const chunk of req) chunks.push(chunk as Buffer);
    received.push({ method: req.method ?? '', path: req.url ?? '', headers: req.headers, body: Buffer.concat(chunks) });
    const next = (queue.length > 1 ? queue.shift() : queue[0]) as Reply;
    if (next.delayMs === Infinity) return;
    if (next.delayMs) await new Promise((resolve) => setTimeout(resolve, next.delayMs));
    res.writeHead(next.status, (next.headers ?? []).flat());
    if (next.breakOff) {
      res.write(next.body ?? '');
      res.socket?.destroy();
      return;
    }
    res.end(next.body ?? '');
  });
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address() as AddressInfo;
  return {
    url: `http://127.0.0.1:${port}`,
    received,
    reply: (...replies) => {
      queue = replies;
      received.length = 0;
    },
    close: () =>
      new Promise((resolve) => {
        server.closeAllConnections();
        server.close(() => resolve());
      }),
  };
}

/** A `target` answer carrying the given extra headers and body. */
export function targetReply(body: string | Uint8Array, headers: [string, string][] = [], status = 200): Reply {
  return {
    status,
    headers: [
      ['X-DD-Answered-By', 'target'],
      ['X-DD-Target-Outcome', status === 200 ? 'delivered' : 'absent'],
      ['X-DD-Request-Id', 'req-1'],
      ...headers,
    ],
    body,
  };
}
