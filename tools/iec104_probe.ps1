param(
    [string]$TargetHost = '127.0.0.1',
    [int]$Port = 2404,
    [int]$Seconds = 5
)

$ErrorActionPreference = 'Stop'

$client = New-Object System.Net.Sockets.TcpClient
$client.Connect($TargetHost, $Port)
$client.ReceiveTimeout = 300
$stream = $client.GetStream()

function Send-Bytes([byte[]]$b) { $stream.Write($b, 0, $b.Length); $stream.Flush() }

# STARTDT act
Send-Bytes ([byte[]](0x68, 0x04, 0x07, 0x00, 0x00, 0x00))
Start-Sleep -Milliseconds 200

# General interrogation: TI=100 VSQ=1 COT=6 CA=1 IOA=0
$asdu = [byte[]](100, 1, 6, 0, 1, 0, 0, 0, 0)
$apdu = New-Object byte[] (6 + $asdu.Length)
$apdu[0] = 0x68
$apdu[1] = 4 + $asdu.Length
[Array]::Copy($asdu, 0, $apdu, 6, $asdu.Length)
Send-Bytes $apdu

$buf = New-Object System.Collections.Generic.List[byte]
$tmp = New-Object byte[] 4096
$sw = [Diagnostics.Stopwatch]::StartNew()
$stat = @{}
$lines = New-Object System.Collections.Generic.List[string]

while ($sw.Elapsed.TotalSeconds -lt $Seconds) {
    if ($stream.DataAvailable) {
        $n = $stream.Read($tmp, 0, $tmp.Length)
        for ($i = 0; $i -lt $n; $i++) { $buf.Add($tmp[$i]) }
    } else {
        Start-Sleep -Milliseconds 30
    }

    while ($buf.Count -ge 2 -and $buf[0] -eq 0x68) {
        $len = [int]$buf[1]
        if ($buf.Count -lt (2 + $len)) { break }
        $frame = $buf.GetRange(0, 2 + $len).ToArray()
        $buf.RemoveRange(0, 2 + $len)
        $body = $frame[2..($frame.Length - 1)]

        if (($body[0] -band 1) -ne 0) {
            $kind = if (($body[0] -band 3) -eq 1) { 'S-frame' } else { 'U-frame 0x{0:X2}' -f [int]$body[0] }
            $lines.Add($kind) | Out-Null
            continue
        }

        $ti = [int]$body[4]
        $cot = [int]$body[6] -band 0x3F
        $ioa = [int]$body[10] + ([int]$body[11] -shl 8) + ([int]$body[12] -shl 16)
        $key = "TI=$ti COT=$cot"
        if ($stat.ContainsKey($key)) { $stat[$key]++ } else { $stat[$key] = 1 }

        if ($ti -eq 13 -and $body.Length -ge 18) {
            $v = [BitConverter]::ToSingle($body, 13)
            $lines.Add(("TI=13(float) COT=$cot IOA=$ioa val={0}" -f [math]::Round($v, 2))) | Out-Null
        } elseif ($ti -eq 3 -and $body.Length -ge 14) {
            $lines.Add(("TI=3 (double) COT=$cot IOA=$ioa state={0}" -f ([int]$body[13] -band 3))) | Out-Null
        } else {
            $lines.Add("TI=$ti COT=$cot IOA=$ioa") | Out-Null
        }
    }
}

$lines | Select-Object -First 16 | ForEach-Object { Write-Output $_ }
Write-Output '--- frame stats ---'
$stat.GetEnumerator() | Sort-Object Name | ForEach-Object { Write-Output ("{0} x{1}" -f $_.Key, $_.Value) }

$client.Close()
