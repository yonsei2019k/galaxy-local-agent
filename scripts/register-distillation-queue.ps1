[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Python,
    [Parameter(Mandatory)][string]$Codex,
    [Parameter(Mandatory)][string]$State
)
$ErrorActionPreference = 'Stop'
$pythonPath = (Resolve-Path -LiteralPath $Python).ProviderPath
$codexPath = (Resolve-Path -LiteralPath $Codex).ProviderPath
$statePath = (Resolve-Path -LiteralPath $State).ProviderPath
$runner = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'distillation-queue.py')).ProviderPath
if ([IO.Path]::GetExtension($pythonPath) -ne '.exe' -or [IO.Path]::GetExtension($codexPath) -ne '.exe') {
    throw 'Python and Codex must resolve to executables.'
}
if ((Split-Path -Leaf $pythonPath) -ieq 'pythonw.exe') {
    $headlessPython = $pythonPath
} else {
    $headlessPython = (Resolve-Path -LiteralPath (Join-Path (Split-Path -Parent $pythonPath) 'pythonw.exe')).ProviderPath
}
$paths = @($runner, $statePath, $codexPath)
if ($paths.Where({ $_ -match '["\r\n]' -or $_.EndsWith('\') }).Count) {
    throw 'Use ordinary absolute paths without quotes or trailing separators.'
}
if (!(Test-Path -LiteralPath (Join-Path $statePath 'queue.sqlite3') -PathType Leaf)) {
    throw 'Initialize the campaign before registering the supervisor.'
}
$taskName = 'ZipHap Distillation Queue'
if (Get-ScheduledTask -TaskName $taskName -TaskPath '\' -ErrorAction SilentlyContinue) {
    throw 'The distillation supervisor is already registered.'
}
$identity = [Security.Principal.WindowsIdentity]::GetCurrent().Name
$actionArgs = @{
    Execute = $headlessPython
    Argument = ('-X utf8 "{0}" --state "{1}" run --codex "{2}"' -f $runner, $statePath, $codexPath)
    WorkingDirectory = (Split-Path -Parent $runner)
}
$action = New-ScheduledTaskAction @actionArgs
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $identity
$principal = New-ScheduledTaskPrincipal -UserId $identity -LogonType Interactive -RunLevel Limited
$settingsArgs = @{
    MultipleInstances = 'IgnoreNew'
    StartWhenAvailable = $true
    AllowStartIfOnBatteries = $true
    DontStopIfGoingOnBatteries = $true
    ExecutionTimeLimit = [TimeSpan]::Zero
    RestartCount = 3
    RestartInterval = New-TimeSpan -Minutes 1
}
$settings = New-ScheduledTaskSettingsSet @settingsArgs
$taskArgs = @{
    TaskName = $taskName
    TaskPath = '\'
    Action = $action
    Trigger = $trigger
    Principal = $principal
    Settings = $settings
    Description = 'Runs the local ZipHap Codex distillation queue.'
}
Register-ScheduledTask @taskArgs | Out-Null
Start-ScheduledTask -TaskName $taskName -TaskPath '\'
