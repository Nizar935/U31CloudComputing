# Create a code for one test window. Terraform only needs its digest and expiry.
param([ValidateRange(5, 60)] [int] $Minutes = 30, [switch] $EnableReplay)

$ErrorActionPreference = 'Stop'
$env:TF_VAR_enable_replay = 'false'
if ($EnableReplay) {
    $rows = Get-Content -LiteralPath "$PSScriptRoot/../data/UNSW-NB15_4.csv" -TotalCount 1000
    if ($rows.Count -ne 1000 -or ($rows | Where-Object { $_.Split(',').Length -ne 49 })) {
        throw 'Expected 1,000 UNSW-NB15 records. Check the Git LFS download.'
    }
    New-Item -ItemType Directory -Force -Path "$PSScriptRoot/.terraform" | Out-Null
    [IO.File]::WriteAllLines("$PSScriptRoot/.terraform/UNSW-NB15_4.csv", [string[]] $rows, [Text.UTF8Encoding]::new($false))
    $env:TF_VAR_enable_replay = 'true'
}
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
