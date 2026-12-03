<?php

declare(strict_types=1);

/*
 * A local HTTP/1.1 server that keeps connections alive and answers every request as a delivered
 * target page, numbering the connection it came on in X-Connection. Prints its address first.
 */

$server = stream_socket_server('tcp://127.0.0.1:0');
if ($server === false) {
    exit(1);
}
fwrite(STDOUT, stream_socket_get_name($server, false) . "\n");

/** @var array<int, resource> $streams */
$streams = [];
/** @var array<int, string> $buffers */
$buffers = [];
$accepted = 0;

while (true) {
    $read = [$server, ...array_values($streams)];
    $write = null;
    $except = null;
    if (stream_select($read, $write, $except, null) === false) {
        exit(1);
    }
    foreach ($read as $stream) {
        if ($stream === $server) {
            $connection = stream_socket_accept($server);
            if ($connection !== false) {
                $streams[++$accepted] = $connection;
                $buffers[$accepted] = '';
            }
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
            $length = preg_match('/^content-length:\s*(\d+)/mi', substr($buffers[$id], 0, $end), $match) === 1 ? (int) $match[1] : 0;
            if (strlen($buffers[$id]) < $end + 4 + $length) {
                break;
            }
            $buffers[$id] = substr($buffers[$id], $end + 4 + $length);
            fwrite($stream, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nX-DD-Answered-By: target\r\nX-DD-Target-Outcome: delivered\r\n"
                . "X-DD-Request-Id: req-1\r\nX-Connection: {$id}\r\n\r\n");
        }
    }
}
