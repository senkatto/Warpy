<?php
// The SSH socket encrypts delivery to the loopback-only application on the VPS.
ini_set('zlib.output_compression', '0');
$host = strtolower(explode(':', $_SERVER['HTTP_HOST'] ?? '', 2)[0]);
$method = $_SERVER['REQUEST_METHOD'];
$technical = $host === 'cc43914.tmweb.ru';
$hosts = ['auroom.one', 'www.auroom.one', 'fendino.ru', 'www.fendino.ru'];
if (!in_array($host, $hosts, true) && !$technical) {
    http_response_code(421);
    exit;
}
if ($technical && (!in_array($method, ['GET', 'HEAD'], true) || isset($_SERVER['HTTP_COOKIE']) || isset($_SERVER['HTTP_AUTHORIZATION']))) {
    http_response_code(403);
    exit;
}
if (!in_array($method, ['GET', 'HEAD', 'POST', 'PUT', 'PATCH', 'DELETE', 'OPTIONS'], true)) {
    http_response_code(405);
    exit;
}
$fendino = in_array($host, ['fendino.ru', 'www.fendino.ru'], true);
$origin = $fendino ? 'fendino.ru' : 'auroom.one';
$uri = $_SERVER['REQUEST_URI'] ?? '/';
if (!str_starts_with($uri, '/')) {
    http_response_code(400);
    exit;
}
if ($host === 'www.' . $origin) {
    http_response_code(301);
    header('Location: https://' . $origin . $uri);
    exit;
}
if ($technical) {
    header('X-Robots-Tag: noindex, nofollow');
}
$socket = dirname(__DIR__) . ($fendino ? '/fendino-origin.sock' : '/auroom-origin.sock');
$hop = ['connection', 'keep-alive', 'proxy-authenticate', 'proxy-authorization', 'te', 'trailer', 'transfer-encoding', 'upgrade', 'content-length'];
$headers = [];
foreach (getallheaders() as $name => $value) {
    $lower = strtolower($name);
    if (in_array($lower, array_merge($hop, ['host', 'accept-encoding', 'forwarded']), true) || str_starts_with($lower, 'x-forwarded-')) {
        continue;
    }
    $headers[] = $name . ': ' . $value;
}
$headers[] = 'X-Forwarded-For: ' . $_SERVER['REMOTE_ADDR'];
$headers[] = 'X-Forwarded-Proto: https';
$headers[] = 'X-Forwarded-Host: ' . $origin;
$c = curl_init('http://' . $origin . $uri);
curl_setopt_array($c, [
    CURLOPT_UNIX_SOCKET_PATH => $socket,
    CURLOPT_CUSTOMREQUEST => $method,
    CURLOPT_HTTPHEADER => $headers,
    CURLOPT_FOLLOWLOCATION => false,
    CURLOPT_CONNECTTIMEOUT => 8,
    CURLOPT_TIMEOUT => 120,
    CURLOPT_HEADERFUNCTION => static function ($curl, $line) use ($hop) {
        if (preg_match('/^HTTP\/\S+\s+(\d+)/', $line, $match)) {
            if ((int)$match[1] >= 200) {
                http_response_code((int)$match[1]);
            }
        } elseif (str_contains($line, ':') && !in_array(strtolower(explode(':', $line, 2)[0]), $hop, true)) {
            header(rtrim($line), false);
        }
        return strlen($line);
    },
    CURLOPT_WRITEFUNCTION => static function ($curl, $chunk) {
        echo $chunk;
        flush();
        return strlen($chunk);
    },
]);
if ($method === 'HEAD') {
    curl_setopt($c, CURLOPT_NOBODY, true);
} elseif (!in_array($method, ['GET', 'HEAD'], true)) {
    curl_setopt($c, CURLOPT_POSTFIELDS, file_get_contents('php://input'));
}
if (curl_exec($c) === false) {
    $error = curl_error($c);
    if (curl_errno($c) === CURLE_COULDNT_CONNECT && @filetype($socket) === 'socket') {
        // A disconnected SSH session can leave its own socket path behind.
        unlink($socket);
    }
    error_log('Web entry upstream connection failed: ' . $error);
    if (!headers_sent()) {
        http_response_code(502);
        header('Content-Type: text/plain; charset=utf-8');
        echo 'Connection is being restored. Please retry shortly.';
    }
}
curl_close($c);
