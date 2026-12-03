<?php

declare(strict_types=1);

/*
 * A local server for the router-node tests. Prints its port first, then serves until killed.
 *
 *   php node-server.php MODE [HOST] [CERT] [SNI_CERT]
 *
 * MODE: `http` or `tls` answer each request as a delivered target page, echoing the Host header in X-Host and
 * the local address the connection came in on in X-Local; `silent` accepts connections and never speaks; `hang`
 * reads the request and never answers; `reset` reads the request and closes the connection. HOST defaults to
 * 127.0.0.1. CERT is the PEM (certificate and key) for `tls`; SNI_CERT, when given, is served to clients that
 * send the SNI name api.test, and CERT to the others.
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

$held = [];
for (;;) {
    // A client that rejects the certificate fails the accept; serve the next one.
    $connection = @stream_socket_accept($server, -1);
    if ($connection === false) {
        continue;
    }
    if ($mode === 'silent') {
        $held[] = $connection;
        continue;
    }
    $head = '';
    while (!str_contains($head, "\r\n\r\n") && ($line = fgets($connection)) !== false) {
        $head .= $line;
    }
    if (preg_match('/^content-length:\s*(\d+)/mi', $head, $match) === 1 && (int) $match[1] > 0) {
        fread($connection, (int) $match[1]);
    }
    if ($mode === 'hang') {
        $held[] = $connection;
        continue;
    }
    if ($mode !== 'reset') {
        preg_match('/^host:\s*(\S+)/mi', $head, $hostHeader);
        $local = (string) stream_socket_get_name($connection, false);
        fwrite($connection, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\nX-DD-Answered-By: target\r\n"
            . "X-DD-Target-Outcome: delivered\r\nX-DD-Request-Id: req-1\r\nX-Host: " . ($hostHeader[1] ?? '') . "\r\n"
            . 'X-Local: ' . substr($local, 0, (int) strrpos($local, ':')) . "\r\n\r\n");
    }
    fclose($connection);
}
