param(
    [Parameter(Mandatory)][string]$Launcher,
    [Parameter(Mandatory)][version]$Version,
    [ValidatePattern('^[0-9A-Fa-f]{40}$')][string]$Thumbprint,
    [uri]$TimestampUrl
)

$ErrorActionPreference = 'Stop'
$exe = Get-Item -LiteralPath $Launcher
$info = $exe.VersionInfo
foreach ($kind in 'File', 'Product') {
    $display = $info."${kind}Version"
    $numeric = [version]::new($info."${kind}MajorPart", $info."${kind}MinorPart",
        $info."${kind}BuildPart", $info."${kind}PrivatePart")
    if ($display -notin @("$Version", "$Version.0") -or "$numeric" -ne "$Version.0") {
        throw "Unexpected EXE $kind version $display ($numeric), expected $Version"
    }
}

if ($Thumbprint) {
    $cert = Get-ChildItem -Path Cert:\CurrentUser\My, Cert:\LocalMachine\My -CodeSigningCert |
        Where-Object { $_.Thumbprint -eq $Thumbprint -and $_.HasPrivateKey -and
            $_.NotBefore -le (Get-Date) -and $_.NotAfter -gt (Get-Date) -and $_.Verify() } |
        Select-Object -First 1
    if (-not $cert) { throw 'No matching valid code signing certificate with private key' }
    $options = @{ FilePath = $exe.FullName; Certificate = $cert; HashAlgorithm = 'SHA256' }
    if ($TimestampUrl) { $options.TimestampServer = $TimestampUrl.AbsoluteUri }
    $exe.IsReadOnly = $false
    $result = Set-AuthenticodeSignature @options
    if ($result.Status -ne 'Valid') { throw $result.StatusMessage }
}

$signature = Get-AuthenticodeSignature -LiteralPath $exe.FullName
if ($Thumbprint -and $signature.SignerCertificate.Thumbprint -ne $Thumbprint) {
    throw 'Signer thumbprint mismatch'
}
if ($TimestampUrl -and -not $signature.TimeStamperCertificate) { throw 'Missing timestamp' }
if ($signature.Status -eq 'Valid') {
    Write-Output "Valid ($($signature.SignerCertificate.Thumbprint))"
} elseif ($signature.Status -eq 'NotSigned' -and -not $Thumbprint) {
    Write-Output 'NotSigned'
} else {
    throw $signature.StatusMessage
}
