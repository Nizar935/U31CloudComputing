param(
    [Parameter(Mandatory)][ValidateSet('Check','Preview','Start','Status','Stop')][string]$Action,
    [ValidateSet('Demo','Comparison','Scaling')][string]$Experiment = 'Demo'
)

$ErrorActionPreference = 'Stop'
$env:AWS_PAGER = ''
$options = @{ ProjectProfile = ''; NoBrowser = $true; ApprovePlan = $true }
if ($Action -in 'Start','Preview') { $options.Experiment = $Experiment }
$access = '/ug31/dashboard/access'
$login = '/ug31/dashboard/login'

function Remove-Ug31Login {
    $names = aws ssm get-parameters --names $access $login --query 'Parameters[].Name' --output json | ConvertFrom-Json
    if ($LASTEXITCODE) { throw 'Could not check Parameter Store.' }
    foreach ($name in $names) {
        aws ssm delete-parameter --name $name | Out-Null
        if ($LASTEXITCODE) { throw 'Could not remove login.' }
    }
}

# Public Actions logs only need a summary. Keep Terraform output and authentication private.
try {
    $lines = @(./Team.ps1 $Action @options *>&1)
    $session = $lines | Where-Object { $_.PSObject.Properties['Login'] }
    if ($Action -eq 'Start') {
        try {
            if (!$session.Login -or !$session.Code) { throw 'Missing session.' }
            $code = ConvertFrom-SecureString $session.Code -AsPlainText
            aws ssm put-parameter --name $access --type SecureString --value $code --overwrite | Out-Null
            if ($LASTEXITCODE) { throw 'Could not save code.' }
            aws ssm put-parameter --name $login --type String --value $session.Login --overwrite | Out-Null
            if ($LASTEXITCODE) { throw 'Could not save address.' }
        } catch {
            ./Team.ps1 Stop -ProjectProfile '' -NoBrowser -ApprovePlan *> $null
            Remove-Ug31Login
            throw 'Session handoff failed.'
        }
        'Open Parameter Store in London. Use /ug31/dashboard/login and /ug31/dashboard/access. Run Stop after the demo. Login expiry leaves AWS running.' >> $env:GITHUB_STEP_SUMMARY
    }
    if ($Action -eq 'Stop') { Remove-Ug31Login }
    foreach ($line in $lines) {
        $text = "$line".Trim()
        if ($text -match '^(Plan: \d+ to add, \d+ to change, \d+ to destroy\.|No changes\.|Already stopped\.|Running / pending / active services|Dashboard load balancers|\d+\s+\d+\s+\d+|\d+)$') {
            Write-Host $text
        }
    }
    Write-Host "$Action completed."
} catch {
    Write-Host "::error::$Action failed. Check London access, session status and queues. Use Team.ps1 locally for private diagnostics. Run Stop if a session partially started."
    exit 1
}
