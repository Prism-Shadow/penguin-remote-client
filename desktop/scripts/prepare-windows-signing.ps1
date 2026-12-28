param([string]$VerifyClient)

$ErrorActionPreference = "Stop"

$verifyOnly = $PSBoundParameters.ContainsKey("VerifyClient")
if ($verifyOnly) {
    $client = $VerifyClient
} else {
    "EVSIGN_REQUIRE=$env:REQUIRE_WINDOWS_SIGNING" | Out-File $env:GITHUB_ENV -Encoding utf8 -Append
    if ($env:REQUIRE_WINDOWS_SIGNING -ne "true") {
        Write-Host "Windows signing is not required for this dry-run; building unsigned."
        exit 0
    }
    if ($env:EVSIGN_KEY_CONFIGURED -ne "true") {
        throw "Missing EVSIGN_KEY secret required for Windows release signing."
    }
    $client = Join-Path $env:RUNNER_TEMP "evsign-client.exe"
    Invoke-WebRequest -Uri "https://mc.evsign.cn/evsign-client-cli-windows-latest" `
        -OutFile $client -MaximumRedirection 5 -TimeoutSec 120
}

Write-Host "EVSign CLI SHA256: $((Get-FileHash -LiteralPath $client -Algorithm SHA256).Hash)"
$signature = Get-AuthenticodeSignature -LiteralPath $client
Write-Host "EVSign CLI Authenticode: $($signature.Status) signer: $($signature.SignerCertificate.Subject)"
if ($signature.Status -ne "Valid" -or $null -eq $signature.SignerCertificate) {
    throw "EVSign CLI requires a valid Authenticode signature and signer certificate."
}
if (-not $verifyOnly) {
    "EVSIGN_CLIENT=$client" | Out-File $env:GITHUB_ENV -Encoding utf8 -Append
}
