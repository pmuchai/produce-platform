param(
    [Parameter(Mandatory = $true)][string]$HandoffPath,
    [string]$PropertiesPath
)
$ErrorActionPreference = 'Stop'
if (-not $PropertiesPath) {
    $PropertiesPath = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\src\main\resources\application.properties'))
}
. "$PSScriptRoot\ServiceConfiguration.ps1"
$source = [IO.File]::ReadAllText($PropertiesPath)
$public = ConvertTo-PrimeRootPublicProperties $source
$handoff = New-PrimeRootConfigurationHandoff $source
$repository = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..')).TrimEnd('\') + '\'
$HandoffPath = [IO.Path]::GetFullPath($HandoffPath)
if ($HandoffPath.StartsWith($repository, [StringComparison]::OrdinalIgnoreCase)) {
    throw 'The protected handoff must be outside the Git repository.'
}
if (Test-Path -LiteralPath $HandoffPath) { throw 'Refusing to overwrite an existing protected handoff.' }
$directory = Split-Path -Parent $HandoffPath
if (Test-Path -LiteralPath $directory) {
    throw 'Use a new dedicated handoff directory so unrelated permissions are not changed.'
}
$null = New-Item -ItemType Directory -Path $directory
$acl = New-Object Security.AccessControl.DirectorySecurity
$acl.SetAccessRuleProtection($true, $false)
$sids = @([Security.Principal.WindowsIdentity]::GetCurrent().User.Value, 'S-1-5-18', 'S-1-5-32-544')
foreach ($sid in $sids) {
    $acl.AddAccessRule((New-Object Security.AccessControl.FileSystemAccessRule(
        (New-Object Security.Principal.SecurityIdentifier($sid)), 'FullControl',
        'ContainerInherit,ObjectInherit', 'None', 'Allow')))
}
Set-Acl -LiteralPath $directory -AclObject $acl
[IO.File]::WriteAllBytes($HandoffPath, (Protect-PrimeRootText $handoff))
$recovered = Unprotect-PrimeRootText ([IO.File]::ReadAllBytes($HandoffPath))
if ($recovered -cne $handoff -or -not (Read-PrimeRootConfigurationHandoff $recovered)) {
    throw 'Protected configuration verification failed; source properties were not changed.'
}
[IO.File]::WriteAllText($PropertiesPath, $public, (New-Object Text.UTF8Encoding($false)))
$source = $null
$handoff = $null
$recovered = $null
Write-Output 'Source credentials sanitized. The encrypted, access-restricted handoff is ready for an administrator.'
