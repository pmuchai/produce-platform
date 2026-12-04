param(
    [Parameter(Mandatory = $true)][string]$StartupRoot,
    [string]$PropertiesPath,
    [string]$ProtectedConfigurationPath,
    [string]$ApplicationJar,
    [Parameter(Mandatory = $true)][string]$ResultPath,
    [switch]$Elevated
)
$ErrorActionPreference = 'Stop'
if (-not $PropertiesPath) {
    $PropertiesPath = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\src\main\resources\application.properties'))
}
$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = New-Object Security.Principal.WindowsPrincipal($identity)
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    if ($Elevated) { throw 'Administrator elevation was not granted.' }
    $arguments = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', "`"$PSCommandPath`"",
        '-StartupRoot', "`"$StartupRoot`"", '-PropertiesPath', "`"$PropertiesPath`"",
        '-ResultPath', "`"$ResultPath`"", '-Elevated')
    if ($ApplicationJar) { $arguments += @('-ApplicationJar', "`"$ApplicationJar`"") }
    if ($ProtectedConfigurationPath) { $arguments += @('-ProtectedConfigurationPath', "`"$ProtectedConfigurationPath`"") }
    $process = Start-Process "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" `
        -Verb RunAs -ArgumentList $arguments -WindowStyle Hidden -Wait -PassThru
    exit $process.ExitCode
}
try {
    $stage = 'Checking service ownership'
    $StartupRoot = (Resolve-Path -LiteralPath $StartupRoot).Path
    $service = Get-CimInstance Win32_Service -Filter "Name='PrimeRootApplication'"
    if (-not $service -or $service.PathName.Trim('"') -ne (Join-Path $StartupRoot 'PrimeRootApplication.exe')) {
        throw 'The application service does not belong to this startup directory.'
    }
    . "$StartupRoot\Common.ps1"
    . "$PSScriptRoot\ServiceConfiguration.ps1"
    if ((Get-Service PrimeRootApplication).Status -ne 'Stopped') {
        Invoke-OwnedService PrimeRootApplication stop
    }
    if (Get-NetTCPConnection -State Listen -LocalPort 8080 -ErrorAction SilentlyContinue) {
        throw 'Port 8080 is occupied. Stop the development instance before updating the service.'
    }
    if ($ProtectedConfigurationPath -or -not $ApplicationJar) {
        $stage = 'Protecting private service configuration'
        $acl = New-Object Security.AccessControl.DirectorySecurity
        $acl.SetAccessRuleProtection($true, $false)
        foreach ($sid in @('S-1-5-18', 'S-1-5-32-544', 'S-1-5-19')) {
            $rights = if ($sid -eq 'S-1-5-19') { 'ReadAndExecute' } else { 'FullControl' }
            $acl.AddAccessRule((New-Object Security.AccessControl.FileSystemAccessRule(
                (New-Object Security.Principal.SecurityIdentifier($sid)), $rights,
                'ContainerInherit,ObjectInherit', 'None', 'Allow')))
        }
        Set-Acl -LiteralPath (Join-Path $StartupRoot 'private') -AclObject $acl
        $stage = 'Importing and sanitizing configuration'
        $imported = Import-PrimeRootChatSettings -PropertiesPath $PropertiesPath -StartupRoot $StartupRoot `
            -RepositoryRoot ([IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))) `
            -ProtectedConfigurationPath $ProtectedConfigurationPath
        Copy-Item -LiteralPath "$PSScriptRoot\ServiceConfiguration.ps1" -Destination "$StartupRoot\ServiceConfiguration.ps1" -Force
        Copy-Item -LiteralPath "$PSScriptRoot\Start-Application.ps1" -Destination "$StartupRoot\Start-Application.ps1" -Force
        $status = @{ Success = $true; Action = 'Configured'; ChatEnabled = $true; SecretsPrinted = $false
            PreviouslyCommittedCredentialFields = @($imported.PreviouslyCommittedCredentialFields) }
    }
    if ($ApplicationJar) {
        $stage = 'Validating sanitized build'
        $ApplicationJar = (Resolve-Path -LiteralPath $ApplicationJar).Path
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $archive = [IO.Compression.ZipFile]::OpenRead($ApplicationJar)
        try {
            $stage = 'Deploying application and starting service'
            $entry = $archive.GetEntry('BOOT-INF/classes/application.properties')
            if (-not $entry) { throw 'The selected JAR is not a packaged Spring Boot application.' }
            $reader = New-Object IO.StreamReader($entry.Open())
            try { $properties = $reader.ReadToEnd() } finally { $reader.Dispose() }
            foreach ($name in @('spring.datasource.password',
                'spring.security.oauth2.client.registration.keycloak.client-secret', 'spring.ai.openai.api-key')) {
                if (-not [regex]::IsMatch($properties, '(?m)^' + [regex]::Escape($name) + '=\$\{[A-Z_]+:\}\r?$')) {
                    throw 'The selected JAR must contain only empty-fallback credential placeholders.'
                }
            }
        } finally { $archive.Dispose() }
        $installed = Join-Path $StartupRoot 'application.jar'
        $backup = Join-Path $StartupRoot ('private\application-before-chat-' + [Guid]::NewGuid().ToString('N') + '.jar')
        Copy-Item -LiteralPath $installed -Destination $backup
        try {
            Copy-Item -LiteralPath $ApplicationJar -Destination $installed -Force
            if ((Get-FileHash $ApplicationJar -Algorithm SHA256).Hash -ne (Get-FileHash $installed -Algorithm SHA256).Hash) {
                throw 'The deployed JAR hash does not match the build.'
            }
            Set-Service -Name PrimeRootApplication -StartupType Automatic
            Invoke-OwnedService PrimeRootApplication start
            $settings = Get-StartupSettings
            Wait-Ready -Url "$($settings.ApplicationUrl)/actuator/health" -Health -TimeoutSeconds $settings.ReadinessTimeoutSeconds
        } catch {
            if ((Get-Service PrimeRootApplication).Status -ne 'Stopped') {
                Invoke-OwnedService PrimeRootApplication stop
            }
            Copy-Item -LiteralPath $backup -Destination $installed -Force
            Invoke-OwnedService PrimeRootApplication start
            throw 'Deployment failed and the previous application JAR was restored.'
        }
        $status = @{ Success = $true; Action = 'Deployed'; Health = 'UP'; Automatic = $true
            JarSha256 = (Get-FileHash $installed -Algorithm SHA256).Hash }
    }
    [IO.File]::WriteAllText($ResultPath, ($status | ConvertTo-Json), (New-Object Text.UTF8Encoding($false)))
    exit 0
} catch {
    [IO.File]::WriteAllText($ResultPath, (@{ Success = $false; Stage = $stage; ErrorType = $_.Exception.GetType().Name
        Error = 'Service update failed. Inspect configuration and Windows service readiness.' } |
        ConvertTo-Json), (New-Object Text.UTF8Encoding($false)))
    exit 1
}
