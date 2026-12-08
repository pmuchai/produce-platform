function Resolve-PrimeRootUpdatePaths {
    param([string]$StartupRoot, [string]$PropertiesPath, [string]$ProtectedConfigurationPath,
        [string]$ApplicationJar, [string]$ResultPath)
    $paths = [ordered]@{}
    foreach ($name in @('StartupRoot', 'PropertiesPath', 'ProtectedConfigurationPath', 'ApplicationJar', 'ResultPath')) {
        $value = Get-Variable -Name $name -ValueOnly
        if (-not $value) { $paths[$name] = $null; continue }
        $absolute = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($value)
        if ($name -eq 'ResultPath') {
            if (-not (Test-Path -LiteralPath (Split-Path -Parent $absolute) -PathType Container)) {
                throw 'The result directory must exist before elevation.'
            }
        } elseif (-not (Test-Path -LiteralPath $absolute)) {
            throw 'An update input path does not exist.'
        }
        $paths[$name] = $absolute
    }
    return $paths
}

function ConvertFrom-PrimeRootJavaPropertyEscape {
    param([string]$Text)
    return [regex]::Replace($Text, '\\u([0-9a-fA-F]{4})|\\(.)', {
        param($match)
        if ($match.Groups[1].Success) { return [string][char][Convert]::ToInt32($match.Groups[1].Value, 16) }
        switch -CaseSensitive ($match.Groups[2].Value) {
            't' { return "`t" }
            'n' { return "`n" }
            'r' { return "`r" }
            'f' { return "`f" }
            default { return $match.Groups[2].Value }
        }
    })
}

function Assert-PrimeRootSanitizedJar {
    param([string]$ApplicationJar)
    Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
    $archive = [IO.Compression.ZipFile]::OpenRead($ApplicationJar)
    try {
        $entries = @($archive.Entries | Where-Object FullName -CEQ 'BOOT-INF/classes/application.properties')
        if ($entries.Count -ne 1) { throw 'The JAR must contain exactly one application.properties entry.' }
        $reader = New-Object IO.StreamReader($entries[0].Open())
        try { $text = $reader.ReadToEnd() } finally { $reader.Dispose() }
        $values = @()
        $logical = ''
        foreach ($line in [regex]::Split($text + "`n", '\r\n|\n|\r')) {
            if (-not $logical -and $line -match '^[ \t\f]*[#!]') { continue }
            $part = if ($logical) { $line.TrimStart(" `t`f".ToCharArray()) } else { $line }
            $logical += $part
            if ([regex]::Match($logical, '\\+$').Length % 2 -eq 1) {
                $logical = $logical.Substring(0, $logical.Length - 1)
                continue
            }
            $declaration = [regex]::Match($logical, '^[ \t\f]*((?:\\.|[^\s=:#!\\])(?:\\.|[^\s=:\\])*)[ \t\f]*(?:[=:][ \t\f]*)?(.*)$')
            if ($declaration.Success) {
                $values += [pscustomobject]@{
                    Key = ConvertFrom-PrimeRootJavaPropertyEscape $declaration.Groups[1].Value
                    Value = ConvertFrom-PrimeRootJavaPropertyEscape $declaration.Groups[2].Value
                }
            }
            $logical = ''
        }
        foreach ($item in @{
            'spring.datasource.password' = '${PRIMEROOT_DB_PASSWORD:}'
            'spring.security.oauth2.client.registration.keycloak.client-secret' = '${PRIMEROOT_KEYCLOAK_CLIENT_SECRET:}'
            'spring.ai.openai.api-key' = '${PRIMEROOT_AZURE_OPENAI_API_KEY:}'
        }.GetEnumerator()) {
            $declarations = @($values | Where-Object Key -CEQ $item.Key)
            if ($declarations.Count -ne 1 -or $declarations[0].Value -cne $item.Value) {
                throw 'Credential properties must occur exactly once with their empty-fallback PRIMEROOT placeholders.'
            }
        }
    } finally { $archive.Dispose() }
}

function Invoke-PrimeRootServiceUpdate {
    param([string]$StartupRoot, [string]$PropertiesPath, [string]$ProtectedConfigurationPath,
        [string]$ApplicationJar, [string]$ScriptRoot, [string]$RepositoryRoot)
    $ErrorActionPreference = 'Stop'
    $stage = 'Validating update inputs'
    $snapshot = $null
    $originalAcl = $null
    $mutating = $false
    $serviceUpdateStarted = $false
    $deploymentStarted = $false
    $configure = $ProtectedConfigurationPath -or -not $ApplicationJar
    try {
        if ($ApplicationJar) { Assert-PrimeRootSanitizedJar $ApplicationJar }
        $service = Get-CimInstance Win32_Service -Filter "Name='PrimeRootApplication'"
        if (-not $service -or $service.PathName.Trim('"') -ne (Join-Path $StartupRoot 'PrimeRootApplication.exe')) {
            throw 'The application service does not belong to this startup directory.'
        }
        if ($service.State -notin @('Running', 'Stopped')) { throw 'Wait for the service to finish its current transition.' }
        $wasRunning = $service.State -eq 'Running'
        $startType = switch ($service.StartMode) {
            'Auto' { 'Automatic' }
            'Manual' { 'Manual' }
            'Disabled' { 'Disabled' }
            default { throw 'Unknown application service startup mode.' }
        }
        . "$StartupRoot\Common.ps1"
        $previousSettings = Get-StartupSettings
        if ($configure) {
            $null = Import-PrimeRootChatSettings -PropertiesPath $PropertiesPath -StartupRoot $StartupRoot `
                -RepositoryRoot $RepositoryRoot -ProtectedConfigurationPath $ProtectedConfigurationPath -ValidateOnly
        }
        $private = Join-Path $StartupRoot 'private'
        $originalAcl = Get-Acl -LiteralPath $private
        $snapshot = @{}
        foreach ($path in @($PropertiesPath, (Join-Path $StartupRoot 'settings.json'),
            (Join-Path $StartupRoot 'Start-Application.ps1'), (Join-Path $StartupRoot 'ServiceConfiguration.ps1'),
            (Join-Path $private 'azure-openai.bin'))) {
            $snapshot[$path] = if (Test-Path -LiteralPath $path) {
                [Convert]::ToBase64String([IO.File]::ReadAllBytes($path))
            } else { $null }
        }
        $stage = 'Protecting update recovery files'
        $mutating = $true
        $acl = New-Object Security.AccessControl.DirectorySecurity
        $acl.SetAccessRuleProtection($true, $false)
        foreach ($sid in @('S-1-5-18', 'S-1-5-32-544', 'S-1-5-19')) {
            $rights = if ($sid -eq 'S-1-5-19') { 'ReadAndExecute' } else { 'FullControl' }
            $acl.AddAccessRule((New-Object Security.AccessControl.FileSystemAccessRule(
                (New-Object Security.Principal.SecurityIdentifier($sid)), $rights,
                'ContainerInherit,ObjectInherit', 'None', 'Allow')))
        }
        Set-Acl -LiteralPath $private -AclObject $acl
        $recovery = Join-Path $private ('update-recovery-' + [Guid]::NewGuid().ToString('N') + '.bin')
        [IO.File]::WriteAllBytes($recovery, (Protect-PrimeRootText ($snapshot | ConvertTo-Json -Compress)))
        $installed = Join-Path $StartupRoot 'application.jar'
        $backup = $null
        if ($ApplicationJar) {
            $stage = 'Verifying application rollback backup'
            $candidate = Join-Path $private ('application-before-chat-' + [Guid]::NewGuid().ToString('N') + '.jar')
            Copy-Item -LiteralPath $installed -Destination $candidate
            if ((Get-FileHash $candidate -Algorithm SHA256).Hash -ne (Get-FileHash $installed -Algorithm SHA256).Hash) {
                throw 'The application backup does not match the installed JAR.'
            }
            $backup = $candidate
        }
        $stage = 'Stopping application service'
        $serviceUpdateStarted = $true
        if ($wasRunning) { Invoke-OwnedService PrimeRootApplication stop }
        if (Get-NetTCPConnection -State Listen -LocalPort 8080 -ErrorAction SilentlyContinue) {
            throw 'Port 8080 is occupied by another process.'
        }
        if ($configure) {
            $stage = 'Installing protected configuration'
            $imported = Import-PrimeRootChatSettings -PropertiesPath $PropertiesPath -StartupRoot $StartupRoot `
                -RepositoryRoot $RepositoryRoot -ProtectedConfigurationPath $ProtectedConfigurationPath
            Copy-Item -LiteralPath "$ScriptRoot\ServiceConfiguration.ps1" -Destination "$StartupRoot\ServiceConfiguration.ps1" -Force
            Copy-Item -LiteralPath "$ScriptRoot\Start-Application.ps1" -Destination "$StartupRoot\Start-Application.ps1" -Force
        }
        if ($ApplicationJar) {
            $stage = 'Deploying application'
            $deploymentStarted = $true
            Copy-Item -LiteralPath $ApplicationJar -Destination $installed -Force
            if ((Get-FileHash $ApplicationJar -Algorithm SHA256).Hash -ne (Get-FileHash $installed -Algorithm SHA256).Hash) {
                throw 'The deployed JAR hash does not match the build.'
            }
            Set-Service -Name PrimeRootApplication -StartupType Automatic
        }
        if ($ApplicationJar -or $wasRunning) {
            $stage = 'Starting application and checking health'
            Invoke-OwnedService PrimeRootApplication start
            $settings = Get-StartupSettings
            Wait-Ready -Url "$($settings.ApplicationUrl)/actuator/health" -Health -TimeoutSeconds $settings.ReadinessTimeoutSeconds
        }
        return @{
            Success = $true
            Action = if ($ApplicationJar) { 'Deployed' } else { 'Configured' }
            Running = [bool]($ApplicationJar -or $wasRunning)
            PreviouslyCommittedCredentialFields = if ($configure) { @($imported.PreviouslyCommittedCredentialFields) } else { @() }
        }
    } catch {
        $failure = New-Object InvalidOperationException('Service update failed. Inspect the non-secret result and service readiness.')
        $failure.Data['Stage'] = $stage
        if ($mutating) {
            try {
                if ($serviceUpdateStarted) {
                    if ((Get-Service PrimeRootApplication).Status -ne 'Stopped') {
                        Invoke-OwnedService PrimeRootApplication stop
                    }
                    foreach ($path in $snapshot.Keys) {
                        if ($null -ne $snapshot[$path]) {
                            [IO.File]::WriteAllBytes($path, [Convert]::FromBase64String($snapshot[$path]))
                        } elseif (Test-Path -LiteralPath $path) {
                            Remove-Item -LiteralPath $path
                        }
                    }
                    if ($deploymentStarted -and $backup) {
                        Copy-Item -LiteralPath $backup -Destination $installed -Force
                    }
                    Set-Service -Name PrimeRootApplication -StartupType $startType
                }
                Set-Acl -LiteralPath $private -AclObject $originalAcl
                if ($serviceUpdateStarted -and $wasRunning) {
                    Invoke-OwnedService PrimeRootApplication start
                    Wait-Ready -Url "$($previousSettings.ApplicationUrl)/actuator/health" -Health `
                        -TimeoutSeconds $previousSettings.ReadinessTimeoutSeconds
                }
                $failure.Data['RollbackSucceeded'] = $true
            } catch {
                $failure.Data['RollbackSucceeded'] = $false
            }
        }
        throw $failure
    } finally {
        $snapshot = $null
    }
}
