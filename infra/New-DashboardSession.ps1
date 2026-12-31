# Create a code for one test window. Terraform only needs its digest and expiry.
param([ValidateRange(5, 180)] [int] $Minutes = 30, [switch] $EnableReplay)

$ErrorActionPreference = 'Stop'
if (!$EnableReplay -and $Minutes -gt 60) { throw 'Read-only dashboard sessions can last up to 60 minutes.' }
$env:TF_VAR_enable_replay = $EnableReplay.IsPresent.ToString().ToLowerInvariant()
$bytes = New-Object byte[] 32
$random = [System.Security.Cryptography.RandomNumberGenerator]::Create()
$sha = [System.Security.Cryptography.SHA256]::Create()
try {
    $random.GetBytes($bytes)
    $code = -join ($bytes | ForEach-Object { $_.ToString('x2') })
    $digest = $sha.ComputeHash([Text.Encoding]::ASCII.GetBytes($code))
    $env:TF_VAR_browser_access = @{
        code_sha256 = -join ($digest | ForEach-Object { $_.ToString('x2') })
        expires_at = [DateTime]::UtcNow.AddMinutes($Minutes).ToString('yyyy-MM-ddTHH:mm:ssZ')
    } | ConvertTo-Json -Compress
    Write-Output $code
} finally {
    $random.Dispose()
    $sha.Dispose()
}
