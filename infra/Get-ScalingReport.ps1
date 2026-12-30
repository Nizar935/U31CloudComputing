# Run before stopping the test. Only read the current worker service and its metrics.
param(
    [string] $Region = 'eu-west-2',
    [string] $Project = 'ug31'
)
$ErrorActionPreference = 'Stop'
$cluster = "$Project-cluster"
$service = "$Project-worker"
$resource = "service/$cluster/$service"

function Read-AwsReport {
    $json = & aws @args --region $Region --output json --no-cli-pager
    if ($LASTEXITCODE) { throw "Could not read $($args[0]) $($args[1])." }
    $json | ConvertFrom-Json
}

$ecs = Read-AwsReport ecs describe-services --cluster $cluster --services $service
$worker = $ecs.services[0]
if ($worker.status -ne 'ACTIVE') { throw 'Start the worker service before checking scaling.' }
$start = ([DateTimeOffset]$worker.createdAt).UtcDateTime
$end = [DateTime]::UtcNow
if (($end - $start).TotalHours -gt 24) { throw 'This report covers test sessions up to 24 hours.' }
$policies = Read-AwsReport application-autoscaling describe-scaling-policies --service-namespace ecs --resource-id $resource
$policy = $policies.ScalingPolicies | Where-Object PolicyName -eq "$Project-backlog-per-worker"
if (!$policy) { throw 'The backlog policy is missing.' }
$target = $policy.TargetTrackingScalingPolicyConfiguration.TargetValue
$history = Read-AwsReport application-autoscaling describe-scaling-activities --service-namespace ecs --resource-id $resource

# Match CloudWatch by UTC minute. A missing sample and an empty queue are different.
function Get-MinuteKey($Time) {
    ([DateTimeOffset]$Time).UtcDateTime.ToString('yyyy-MM-ddTHH:mm:00Z')
}

function Read-Minutes($Namespace, $Metric, $Stat, $Dimensions) {
    $points = Read-AwsReport cloudwatch get-metric-statistics --namespace $Namespace --metric-name $Metric `
        --dimensions @Dimensions --statistics $Stat --period 60 `
        --start-time $start.ToString('o') --end-time $end.ToString('o')
    $values = @{}
    foreach ($point in $points.Datapoints) {
        $values[(Get-MinuteKey $point.Timestamp)] = $point.$Stat
    }
    $values
}

$queue = Read-Minutes 'AWS/SQS' ApproximateNumberOfMessagesVisible Sum @("Name=QueueName,Value=$Project-records")
$tasks = Read-Minutes 'ECS/ContainerInsights' RunningTaskCount Average @("Name=ClusterName,Value=$cluster", "Name=ServiceName,Value=$service")
$actions = @{}
foreach ($event in $history.ScalingActivities) {
    $when = ([DateTimeOffset]$event.StartTime).UtcDateTime
    if ($when -lt $start -or $when -gt $end) { continue }
    $matched = $policy.Alarms | Where-Object { $event.Cause.Contains($_.AlarmName) }
    if (!$matched) { continue }
    $key = Get-MinuteKey $when
    $actions[$key] += @("$($when.ToString('HH:mm:ss')) $($event.Description) ($($event.StatusCode))")
}

for ($minute = $start.AddTicks(-($start.Ticks % [TimeSpan]::TicksPerMinute)); $minute -lt $end; $minute = $minute.AddMinutes(1)) {
    $key = Get-MinuteKey $minute
    $backlog = $null
    if ($tasks[$key] -gt 0 -and $queue.ContainsKey($key)) {
        $backlog = [math]::Round($queue[$key] / $tasks[$key], 3)
    }
    [pscustomobject]@{
        minuteUTC = $key
        waiting = $queue[$key]
        runningWorkers = $tasks[$key]
        backlogPerWorker = $backlog
        target = $target
        policyActivityUTC = $actions[$key] -join ', '
    }
}
