param([string]$Base='http://localhost:8081',[int]$Count=100)
$ErrorActionPreference='Stop'
$RunId=[guid]::NewGuid().ToString('N')
$started=Get-Date
$jobs=1..$Count | ForEach-Object -Parallel {
  $body=@{type='NOTIFICATION';payload="simulated load $using:RunId $($_)"}|ConvertTo-Json
  Invoke-RestMethod "$using:Base/jobs" -Method Post -ContentType 'application/json' -Body $body
} -ThrottleLimit 20
$deadline=(Get-Date).AddMinutes(3)
do {
  Start-Sleep -Seconds 1
  $states=$jobs | ForEach-Object -Parallel { (Invoke-RestMethod "$using:Base/jobs/$($_.id)").status } -ThrottleLimit 20
  $done=@($states | Where-Object {$_ -in @('COMPLETED','DEAD_LETTER','CANCELLED')}).Count
} while($done -lt $jobs.Count -and (Get-Date) -lt $deadline)
$seconds=((Get-Date)-$started).TotalSeconds
Write-Output "RunId=$RunId Submitted=$($jobs.Count) Terminal=$done Seconds=$seconds Throughput=$([math]::Round($done/$seconds,2))/s"
$key='load-duplicate-'+[guid]::NewGuid()
$duplicates=1..20 | ForEach-Object -Parallel {
  Invoke-RestMethod "$using:Base/jobs" -Method Post -ContentType 'application/json' -Body (@{type='NOTIFICATION';payload='duplicate';idempotencyKey=$using:key}|ConvertTo-Json)
} -ThrottleLimit 20
Write-Output "Duplicate submissions=20 Distinct IDs=$(@($duplicates.id | Select-Object -Unique).Count)"
$transient=Invoke-RestMethod "$Base/jobs" -Method Post -ContentType 'application/json' -Body '{"type":"DEMO_TRANSIENT","payload":"retry"}'
$permanent=Invoke-RestMethod "$Base/jobs" -Method Post -ContentType 'application/json' -Body '{"type":"DEMO_PERMANENT","payload":"dead"}'
Write-Output "Transient ID=$($transient.id) Permanent ID=$($permanent.id)"
Write-Output 'Inspect /jobs/{id}/attempts and /jobs/dead-letter after a few seconds.'
