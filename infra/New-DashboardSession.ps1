# Create a code for one test window. Terraform only needs its digest and expiry.
param([ValidateRange(5, 60)] [int] $Minutes = 30, [switch] $EnableReplay)

$ErrorActionPreference = 'Stop'
$env:TF_VAR_enable_replay = 'false'
if ($EnableReplay) {
    $project = "$PSScriptRoot/../ug31-cloud-ids"
    $classpath = "$project/target/cloud-ids.jar$([IO.Path]::PathSeparator)$project/target/lib/*"
    & java -Xmx768m -XX:ActiveProcessorCount=3 -cp $classpath ids.data.HeldOutReplay "$PSScriptRoot/../data" $project "$PSScriptRoot/.terraform" | Out-Host
    if ($LASTEXITCODE) { throw 'Held-out export failed. Check the worker build, both saved models and Git LFS files.' }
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
