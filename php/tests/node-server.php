<?php

declare(strict_types=1);

/*
 * A local server for the router-node and connection tests. Prints its port first, then serves until killed.
 *
 *   php node-server.php MODE [HOST] [CERT] [SNI_CERT]
 *
 * MODE: `http` or `tls` keep connections alive and answer each request as a delivered target page, echoing the
 * Host header in X-Host, the local address the connection came in on in X-Local, the connection's number in
 * X-Connection and the number of requests read so far in X-Requests; `once` does the same for the first request
 * on a connection and closes the connection after reading the second; `silent` accepts connections and never
 * speaks; `hang` reads the request and never answers; `reset` reads the request and closes the connection.
 * HOST defaults to 127.0.0.1. CERT is the PEM (certificate and key) for `tls`; SNI_CERT, when given, is served
 * to clients that send the SNI name api.test, and CERT to the others.
 */

/** @var list<string> $args */
$args = $_SERVER['argv'];
[, $mode, $host, $cert, $sniCert] = $args + [1 => 'http', 2 => '127.0.0.1', 3 => '', 4 => ''];
// A server's verify_peer would ask the client for a certificate.
$ssl = ['local_cert' => $cert, 'verify_peer' => false];
if ($sniCert !== '') {
    $ssl['SNI_server_certs'] = ['api.test' => $sniCert];
}
$context = stream_context_create(['ssl' => $ssl]);
$server = stream_socket_server(($mode === 'tls' ? 'tls' : 'tcp') . "://{$host}:0", $errno, $error, STREAM_SERVER_BIND | STREAM_SERVER_LISTEN, $context);
if ($server === false) {
    exit(1);
}
fwrite(STDOUT, explode(':', (string) stream_socket_get_name($server, false))[1] . "\n");

/** @var array<int, resource> $streams open connections by number */
$streams = [];
/** @var array<int, string> $buffers */
$buffers = [];
/** @var array<int, int> $answered requests answered per connection */
$answered = [];
$held = [];
$accepted = 0;
$requests = 0;

for (;;) {
    $read = [$server, ...array_values($streams)];
    $write = null;
    $except = null;
    if (stream_select($read, $write, $except, null) === false) {
        exit(1);
    }
    foreach ($read as $stream) {
        if ($stream === $server) {
            // A client that rejects the certificate fails the accept; serve the next one.
            $connection = @stream_socket_accept($server, -1);
            if ($connection === false) {
                continue;
            }
            if ($mode === 'silent') {
                $held[] = $connection;
                continue;
            }
            $streams[++$accepted] = $connection;
            $buffers[$accepted] = '';
            $answered[$accepted] = 0;
            continue;
        }
        $id = (int) array_search($stream, $streams, true);
        $chunk = fread($stream, 65536);
        if ($chunk === false || ($chunk === '' && feof($stream))) {
            fclose($stream);
            unset($streams[$id], $buffers[$id]);
            continue;
        }
        $buffers[$id] .= $chunk;
        while (($end = strpos($buffers[$id], "\r\n\r\n")) !== false) {
            $head = substr($buffers[$id], 0, $end);
            $length = preg_match('/^content-length:\s*(\d+)/mi', $head, $match) === 1 ? (int) $match[1] : 0;
            if (strlen($buffers[$id]) < $end + 4 + $length) {
                break;
            }
            $buffers[$id] = substr($buffers[$id], $end + 4 + $length);
            $requests++;
            if ($mode === 'hang') {
                continue;
            }
            if ($mode === 'reset' || ($mode === 'once' && $answered[$id] > 0)) {
                fclose($stream);
                unset($streams[$id], $buffers[$id]);
                continue 2;
            }
            $answered[$id]++;
            preg_match('/^host:\s*(\S+)/mi', $head, $hostHeader);
            $local = (string) stream_socket_get_name($stream, false);
            fwrite($stream, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nX-DD-Answered-By: target\r\n"
                . "X-DD-Target-Outcome: delivered\r\nX-DD-Request-Id: req-1\r\nX-Host: " . ($hostHeader[1] ?? '') . "\r\n"
                . 'X-Local: ' . substr($local, 0, (int) strrpos($local, ':')) . "\r\nX-Connection: {$id}\r\n"
                . "X-Requests: {$requests}\r\n\r\n");
        }
    }
}
