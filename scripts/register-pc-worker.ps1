[CmdletBinding()]
param(
    [string]$InstallDirectory = "$env:LOCALAPPDATA\ZipHap\Compute"
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath $InstallDirectory).ProviderPath
$python = Join-Path $root 'python\pythonw.exe'
$supervisor = Join-Path $root 'supervisor.py'
foreach ($path in @($python, $supervisor, (Join-Path $root 'worker\server.py'), (Join-Path $root 'config.json'))) {
    if (!(Test-Path -LiteralPath $path -PathType Leaf)) {
        throw 'Complete first-time ZipHap worker installation before registering the sign-in task.'
    }
}

$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$taskName = "ZipHap Compute Worker ($($identity.User.Value))"
$createOnly = 2
$interactiveUser = 3
$scheduler = New-Object -ComObject 'Schedule.Service'
$scheduler.Connect()
$folder = $scheduler.GetFolder('\')
$task = $scheduler.NewTask(0)
$task.RegistrationInfo.Description = 'Starts the local ZipHap compute worker at Windows sign-in.'
$task.Principal.UserId = $identity.Name
$task.Principal.LogonType = $interactiveUser
$task.Principal.RunLevel = 0  # Limited user privileges.
$task.Settings.MultipleInstances = 2  # IgnoreNew.
$task.Settings.StartWhenAvailable = $true
$task.Settings.DisallowStartIfOnBatteries = $false
$task.Settings.StopIfGoingOnBatteries = $false
$task.Settings.ExecutionTimeLimit = 'PT0S'
$task.Settings.RestartCount = 3
$task.Settings.RestartInterval = 'PT1M'
$trigger = $task.Triggers.Create(9)  # TASK_TRIGGER_LOGON.
$trigger.UserId = $identity.Name
$action = $task.Actions.Create(0)  # TASK_ACTION_EXEC.
$action.Path = $python
$action.Arguments = '-E -s "{0}"' -f $supervisor
$action.WorkingDirectory = $root

$registered = $folder.RegisterTaskDefinition($taskName, $task, $createOnly, $identity.Name, $null, $interactiveUser, $null)
$null = $registered.Run($null)
Write-Output 'The ZipHap worker is registered to start after Windows sign-in.'
