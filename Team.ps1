param(
 [Parameter(Mandatory=$true)][ValidateSet('Check','Preview','Start','Status','Stop')][string]$Action,
 [string]$ProjectProfile='ug31-team',
 [ValidateRange(5,180)][int]$Minutes=30,
 [switch]$NoBrowser,
 [switch]$ApprovePlan,
 [ValidateSet('Demo','Comparison','Scaling')][string]$Experiment='Demo'
)
$ErrorActionPreference='Stop'
if ($PSBoundParameters.ContainsKey('Experiment') -and $Action -notin 'Preview','Start') {
    throw 'Use -Experiment with Preview or Start only. Stop always returns to the shared idle settings.'
}
# Pass these only to this plan. The saved plan carries the settings through apply.
$experimentArgs = @()
if ($Experiment -eq 'Comparison') {
    $experimentArgs = @('-var=min_workers=1','-var=max_workers=1','-var=worker_cpu=512')
} elseif ($Experiment -eq 'Scaling') {
    $experimentArgs = @('-var=min_workers=1','-var=max_workers=2','-var=worker_cpu=256','-var=backlog_target=5')
    if (!$PSBoundParameters.ContainsKey('Minutes')) { $Minutes = 45 }
}
$project = if(Test-Path "$PSScriptRoot/infra/backend.tf"){$PSScriptRoot}else{Join-Path $PSScriptRoot 'Project'}
$changed = 'AWS_PROFILE','AWS_REGION','AWS_DEFAULT_REGION','AWS_PAGER','TF_IN_AUTOMATION','TF_DATA_DIR','TF_WORKSPACE','CHECKPOINT_DISABLE','TF_VAR_run_services','TF_VAR_browser_access','TF_VAR_dashboard','TF_VAR_image_tag','TF_VAR_enable_replay'
$previous = @{}
foreach ($name in $changed) { $previous[$name]=[Environment]::GetEnvironmentVariable($name) }
$planFile=$null
Push-Location $project
try {
    if ($ProjectProfile) { $env:AWS_PROFILE=$ProjectProfile } else { Remove-Item Env:AWS_PROFILE -ErrorAction SilentlyContinue }
    $env:AWS_REGION='eu-west-2'
    $env:AWS_DEFAULT_REGION='eu-west-2'
    $env:AWS_PAGER=''
    $env:TF_IN_AUTOMATION='true'
    $env:TF_DATA_DIR=Join-Path (Get-Location) 'infra/.terraform'
    $env:TF_WORKSPACE='default'
    $env:CHECKPOINT_DISABLE='1'
    foreach ($name in $changed) {
        if ($name -like 'TF_VAR_*' -and $previous[$name] -eq '') {
            Remove-Item -LiteralPath "Env:$name" -ErrorAction SilentlyContinue
        }
    }
    if ((Get-ChildItem Env: | Where-Object Name -Match '^TF_(VAR_|CLI_ARGS)') -or (Get-ChildItem infra -Filter '*.tfvars*')) {throw 'Open a fresh PowerShell window with the original team package and no Terraform overrides.'}
    $bucket='ug31-london-state-26dec-hhf0k1gxq9'
    $key='london/ug31.tfstate'
    $tag=(Get-Content infra/replay-image.txt -Raw).Trim()
    if($tag -notmatch '^(candidate-[a-f0-9]{64}|[a-f0-9]{40})$'){throw 'Invalid replay image tag.'}
    if(!(Test-Path 'infra/backend.tf') -or !(Select-String -Path 'infra/backend.tf' -SimpleMatch $bucket -Quiet) -or ((Test-Path 'infra/terraform.tfstate') -and (Get-Item 'infra/terraform.tfstate').Length -gt 0)){throw 'Use the latest shared package. Do not use local state.'}
    $account=aws sts get-caller-identity --query Account --output text
    if($LASTEXITCODE -or $account -notmatch '^\d{12}$'){throw 'Check your AWS browser login.'}
    $size=aws s3api head-object --bucket $bucket --key $key --expected-bucket-owner $account --query ContentLength --output text
    if($LASTEXITCODE -or [long]$size -lt 1000){throw 'Wrong project or no access to shared state. Do not create a new state.'}
    $jars = @{
        'ingestion/target/traffic-ingestion.jar'='301e51f361d3d9a400c541293cb7be09eed5314cbd43a62ac502fab18b5f112a'
        'results-api/target/results-api.jar'='8ce5eb4fb9e0dcd93e2013c97e97ff9c54ad3723c35f0b7d7e71bb1e0904fe60'
    }
    foreach ($jar in $jars.GetEnumerator()) {
        if (!(Test-Path -LiteralPath $jar.Key)) {
            $parent = Split-Path $jar.Key
            New-Item -ItemType Directory -Force -Path $parent | Out-Null
            $tmp=Join-Path $parent ([guid]::NewGuid().ToString() + '.download')
            try {
                aws s3api get-object --bucket "ug31-models-$account" --expected-bucket-owner $account --key "releases/lambda/$($jar.Value).jar" $tmp | Out-Null
                if ($LASTEXITCODE -or (Get-FileHash $tmp).Hash -ne $jar.Value) {throw 'Could not verify the shared Lambda build.'}
                Move-Item -LiteralPath $tmp -Destination $jar.Key
            } finally {
                if (Test-Path -LiteralPath $tmp) {Remove-Item -LiteralPath $tmp}
            }
        }
        if ((Get-FileHash $jar.Key).Hash -ne $jar.Value) {throw "Different local build at $($jar.Key). Use the team package in its own folder."}
    }
    terraform -chdir=infra init -input=false -lockfile=readonly -no-color
    if($LASTEXITCODE){throw 'Check Terraform 1.13.5, access and network.'}
    $outputs=terraform -chdir=infra output -json | Out-String | ConvertFrom-Json
    if($LASTEXITCODE -or $outputs.cluster_name.value -ne 'ug31-cluster' -or $outputs.results_table.value -ne 'ug31-results' -or $outputs.ecr_url.value -ne "$account.dkr.ecr.eu-west-2.amazonaws.com/ug31-worker"){throw 'Check the shared state and account.'}
    Write-Host 'Connected to UG31 in London.'

    function Show-Ug31Status {
        Write-Host 'Running / pending / active services'
        aws ecs describe-clusters --clusters ug31-cluster --query 'clusters[0].[runningTasksCount,pendingTasksCount,activeServicesCount]' --output text
        if ($LASTEXITCODE){throw 'Check ECS access.'}
        Write-Host 'Dashboard load balancers'
        aws elbv2 describe-load-balancers --query "length(LoadBalancers[?LoadBalancerName=='ug31-dashboard'])" --output text
        if ($LASTEXITCODE){throw 'Check load balancer access.'}
    }
    if($Action -eq 'Status'){ Show-Ug31Status; return }
    if($outputs.fitness_jobs_queue_url){throw 'A feature search is configured. Finish that experiment before using the replay controls.'}
    if($Action -eq 'Check'){
        terraform -chdir=infra validate
        if($LASTEXITCODE){throw 'Invalid configuration'}
        Show-Ug31Status
        if(!$outputs.browser_login -and !$outputs.service_name){
            terraform -chdir=infra plan -lock-timeout=10s -input=false -detailed-exitcode -var=run_services=false
            if($LASTEXITCODE){throw 'Idle plan has changes or failed. Check with the team first.'}
        }
        return
    }
    $stop=$Action -eq 'Stop'
    if(!$stop){
        if($outputs.browser_login -or $outputs.service_name){throw 'Already running. Ask the person who started it for the link and code.'}
        foreach ($repo in 'ug31-worker','ug31-dashboard') {
            aws ecr describe-images --repository-name $repo --image-ids "imageTag=$tag" --query 'imageDetails[0].imagePushedAt' --output text
            if($LASTEXITCODE){throw "Check image in $repo"}
        }
        $files=@{
            'inputs/heldout-42.csv'='003a50e3782c06667c30d40f5e5b5d32cfd0d92cffe118ea404a050447adb716'
            'scoring/labels.csv'='cdfc8e3f7a38f6f8a589ad585310e798f75d027de1b1c9ec03686633197ace24'
        }
        foreach($item in $files.GetEnumerator()){
            $checksum=aws s3api head-object --bucket $outputs.model_bucket.value --key "datasets/seed42-v1/$($item.Key)" --checksum-mode ENABLED --query ChecksumSHA256 --output text
            if ($LASTEXITCODE -or ([BitConverter]::ToString([Convert]::FromBase64String($checksum))).Replace('-','') -ne $item.Value){throw "Check the shared dataset $($item.Key)"}
        }
        $env:TF_VAR_image_tag=$tag
        $env:TF_VAR_dashboard=@{image_tag=$tag}|ConvertTo-Json -Compress
        $env:TF_VAR_run_services='true'
        Write-Host "Session settings: $Experiment ($Minutes minutes of dashboard access)."
        $code=./infra/New-DashboardSession.ps1 -Minutes $Minutes -EnableReplay
        if(!$code){throw 'Could not create login.'}
    } else {
        if (!$outputs.browser_login -and !$outputs.service_name) { Write-Host 'Checking for partially started session resources.' }
        $env:TF_VAR_run_services='false'
        foreach($url in $outputs.queue_url.value,$outputs.dead_letter_queue_url.value){
            $q=aws sqs get-queue-attributes --queue-url $url --attribute-names ApproximateNumberOfMessages ApproximateNumberOfMessagesNotVisible ApproximateNumberOfMessagesDelayed --query Attributes --output json |Out-String|ConvertFrom-Json
            if($LASTEXITCODE -or !$q){throw 'Could not read queue status'}
            $q | Format-List | Out-Host
            if (@($q.PSObject.Properties | Where-Object Value -ne '0').Count -gt 0){
                if ($ApprovePlan) { throw 'Queue is not empty. Check the replay and failed records before stopping.' }
                Write-Warning 'Queue is not empty. Wait for the replay to finish and investigate failed records before confirming.'
            }
        }
    }
    if($Action -eq 'Preview'){
        terraform -chdir=infra plan -input=false -lock-timeout=10s @experimentArgs
        if ($LASTEXITCODE){throw 'Preview failed.'}
        Write-Host 'Preview only. Nothing was started.'
        return
    }
    Write-Host 'Check the plan. Keep the models, results, queues and repositories. Only confirm if the team is ready.'
    $planFile=Join-Path $env:TF_DATA_DIR ("session-" + [guid]::NewGuid() + ".tfplan")
    terraform -chdir=infra plan -no-color -input=false -lock-timeout=10s "-out=$planFile" @experimentArgs
    if($LASTEXITCODE){throw 'Plan failed.'}
    $plan=terraform -chdir=infra show -json $planFile | Out-String | ConvertFrom-Json
    if($LASTEXITCODE -or !$plan.resource_changes){throw 'Could not review plan.'}
    if($stop -and !($plan.resource_changes | Where-Object { $_.mode -eq 'managed' -and $_.change.actions -ne 'no-op' })){ Show-Ug31Status; Write-Host 'Already stopped.'; return }
    foreach($r in $plan.resource_changes){
        $actionList=$r.change.actions -join ','
        if ($r.mode -ne 'managed' -or $actionList -eq 'no-op') {continue}
        if ($r.address -eq 'aws_ecs_task_definition.worker' -and $actionList -in 'create,delete','delete,create'){continue}
        if ($r.address -match 'fitness|build|goaga|^aws_(s3_|sqs_|dynamodb_|ecr_|codebuild_)' -or
            (!$stop -and $actionList -ne 'create') -or ($stop -and $actionList -ne 'delete') -or
            $r.address -notmatch '\['){throw "Unexpected change to $($r.address). Check the shared setup before continuing."}
    }
    if(!$ApprovePlan -and (Read-Host 'Type yes to apply this plan') -cne 'yes'){throw 'Cancelled.'}
    terraform -chdir=infra apply -no-color -input=false $planFile
    if($LASTEXITCODE){throw 'Apply failed or cancelled. Run Status and check before leaving.'}
    if($stop){
        Show-Ug31Status
        terraform -chdir=infra plan -input=false -detailed-exitcode -lock-timeout=10s
        if($LASTEXITCODE){throw 'Check the idle configuration before leaving.'}
    } else {
        $url=terraform -chdir=infra output -raw browser_login
        if($LASTEXITCODE -or $url -notmatch '^https://[a-z0-9-]+[.]execute-api[.]eu-west-2[.]amazonaws[.]com/login$'){throw 'Check the login address.'}
        Write-Host "Login link $url"
        if (!$NoBrowser){ Write-Host "Private code $code" }
        Write-Host 'Expiry does not shut down AWS. Run Stop after the demo.'
        aws ecs wait services-stable --cluster ug31-cluster --services ug31-worker ug31-dashboard
        if($LASTEXITCODE){throw 'Check ECS readiness. Keep the code above.'}
        if ($NoBrowser) { [pscustomobject]@{Login=$url;Code=(ConvertTo-SecureString $code -AsPlainText -Force)} }
        else { Start-Process -FilePath $url }
    }
} finally {
    if ($planFile -and (Test-Path -LiteralPath $planFile)){Remove-Item -LiteralPath $planFile -Force -ErrorAction SilentlyContinue}
    foreach ($name in $changed) {
        if ($null -eq $previous[$name]) { Remove-Item -LiteralPath "Env:$name" -ErrorAction SilentlyContinue }
        else { [Environment]::SetEnvironmentVariable($name,$previous[$name]) }
    }
    Pop-Location
}
