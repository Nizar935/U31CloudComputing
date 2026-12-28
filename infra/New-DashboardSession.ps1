# Create a code for one test window. Terraform only needs its digest and expiry.
param([ValidateRange(5, 60)] [int] $Minutes = 30)

$ErrorActionPreference = 'Stop'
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
