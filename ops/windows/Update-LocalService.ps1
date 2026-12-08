param(
    [Parameter(Mandatory = $true)][string]$StartupRoot,
    [string]$PropertiesPath,
    [string]$ProtectedConfigurationPath,
    [string]$ApplicationJar,
    [Parameter(Mandatory = $true)][string]$ResultPath,
    [switch]$Elevated
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\ServiceConfiguration.ps1"
. "$PSScriptRoot\ServiceUpdate.ps1"
try {
    if (-not $PropertiesPath) {
        $PropertiesPath = Join-Path $PSScriptRoot '..\..\src\main\resources\application.properties'
    }
    $paths = Resolve-PrimeRootUpdatePaths -StartupRoot $StartupRoot -PropertiesPath $PropertiesPath `
        -ProtectedConfigurationPath $ProtectedConfigurationPath -ApplicationJar $ApplicationJar -ResultPath $ResultPath
    $ResultPath = $paths.ResultPath
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = New-Object Security.Principal.WindowsPrincipal($identity)
    if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
        if ($Elevated) { throw 'Administrator elevation was not granted.' }
        $arguments = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', "`"$PSCommandPath`"", '-Elevated')
        foreach ($name in $paths.Keys) {
            if ($paths[$name]) { $arguments += @("-$name", "`"$($paths[$name])`"") }
        }
        $process = Start-Process "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" `
            -Verb RunAs -ArgumentList $arguments -WindowStyle Hidden -Wait -PassThru
        exit $process.ExitCode
    }
    $paths.Remove('ResultPath')
    $status = Invoke-PrimeRootServiceUpdate @paths -ScriptRoot $PSScriptRoot `
        -RepositoryRoot ([IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..')))
    [IO.File]::WriteAllText($ResultPath, ($status | ConvertTo-Json), (New-Object Text.UTF8Encoding($false)))
    exit 0
} catch {
    $status = @{
        Success = $false
        Stage = $_.Exception.Data['Stage']
        RollbackSucceeded = $_.Exception.Data['RollbackSucceeded']
        Error = 'Service update failed. Check input paths, configuration and service readiness.'
    }
    try {
        [IO.File]::WriteAllText($ResultPath, ($status | ConvertTo-Json), (New-Object Text.UTF8Encoding($false)))
    } catch {
        Write-Error 'Service update failed and its result could not be written.'
    }
    exit 1
}
