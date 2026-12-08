. "$PSScriptRoot\ServiceConfiguration.ps1"
. "$PSScriptRoot\ServiceUpdate.ps1"

function Get-StartupSettings { }
function Invoke-OwnedService { param($Name, $Action) }
function Wait-Ready { param($Url, $TimeoutSeconds, [switch]$Health) }

function New-TestApplicationJar {
    param([string]$Path, [string]$Properties)
    Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
    $archive = [IO.Compression.ZipFile]::Open($Path, [IO.Compression.ZipArchiveMode]::Create)
    try {
        $entry = $archive.CreateEntry('BOOT-INF/classes/application.properties')
        $writer = New-Object IO.StreamWriter($entry.Open())
        try { $writer.Write($Properties) } finally { $writer.Dispose() }
    } finally { $archive.Dispose() }
}

$safeProperties = @'
spring.datasource.password=${PRIMEROOT_DB_PASSWORD:}
spring.security.oauth2.client.registration.keycloak.client-secret=${PRIMEROOT_KEYCLOAK_CLIENT_SECRET:}
spring.ai.openai.api-key=${PRIMEROOT_AZURE_OPENAI_API_KEY:}
'@

Describe 'Prime Root packaged credential validation' {
    It 'accepts the sanitized application properties' {
        $jar = Join-Path $TestDrive 'safe.jar'
        New-TestApplicationJar $jar $safeProperties
        { Assert-PrimeRootSanitizedJar $jar } | Should Not Throw
    }

    It 'rejects duplicates including Java property separators, escapes and continuations' {
        $duplicates = @(
            'spring.datasource.password=synthetic-secret'
            'spring.datasource.password : synthetic-secret'
            'spring.datasource.password synthetic-secret'
            'spring.datasource.pass\u0077ord=synthetic-secret'
            "spring.datasource.pass\`n word=synthetic-secret"
            'spring.datasource.password=synthetic-secret\'
            "# ignored comment \`nspring.datasource.password=synthetic-secret"
            'spring.security.oauth2.client.registration.keycloak.client-secret=synthetic-secret'
            'spring.ai.openai.api-key=synthetic-secret'
            'spring.ai.openai.api-key=${PRIMEROOT_AZURE_OPENAI_API_KEY:}'
        )
        foreach ($duplicate in $duplicates) {
            $jar = Join-Path $TestDrive ([Guid]::NewGuid().ToString('N') + '.jar')
            New-TestApplicationJar $jar ($safeProperties + "`n" + $duplicate)
            { Assert-PrimeRootSanitizedJar $jar } | Should Throw
        }
    }

    It 'rejects missing credentials, literal values and nonempty fallbacks' {
        foreach ($replacement in @('', 'spring.ai.openai.api-key=synthetic-secret',
            'spring.ai.openai.api-key=${PRIMEROOT_AZURE_OPENAI_API_KEY:synthetic-secret}')) {
            $jar = Join-Path $TestDrive ([Guid]::NewGuid().ToString('N') + '.jar')
            New-TestApplicationJar $jar ($safeProperties.Replace(
                'spring.ai.openai.api-key=${PRIMEROOT_AZURE_OPENAI_API_KEY:}', $replacement))
            { Assert-PrimeRootSanitizedJar $jar } | Should Throw
        }
    }
}

Describe 'Prime Root elevated update path handling' {
    It 'resolves every supplied path in the callers directory before elevation' {
        $root = Join-Path $TestDrive 'path fixture'
        $null = New-Item -ItemType Directory -Path $root
        foreach ($name in @('application.properties', 'handoff.bin', 'application.jar')) {
            [IO.File]::WriteAllText((Join-Path $root $name), 'synthetic')
        }
        Push-Location $root
        try {
            $paths = Resolve-PrimeRootUpdatePaths -StartupRoot '.' -PropertiesPath '.\application.properties' `
                -ProtectedConfigurationPath '.\handoff.bin' -ApplicationJar '.\application.jar' -ResultPath '.\result.json'
        } finally { Pop-Location }
        foreach ($name in $paths.Keys) {
            [IO.Path]::IsPathRooted($paths[$name]) | Should Be $true
            $paths[$name].StartsWith($root, [StringComparison]::OrdinalIgnoreCase) | Should Be $true
        }
        $paths.ResultPath | Should Be (Join-Path $root 'result.json')
    }
}

Describe 'Prime Root service update transaction' {
    BeforeEach {
        $script:root = Join-Path $TestDrive ([Guid]::NewGuid().ToString('N'))
        $null = New-Item -ItemType Directory -Path (Join-Path $root 'private') -Force
        $script:properties = Join-Path $root 'application.properties'
        $script:jar = Join-Path $root 'new.jar'
        $script:source = @'
spring.datasource.password=${PRIMEROOT_DB_PASSWORD:}
spring.security.oauth2.client.registration.keycloak.client-secret=${PRIMEROOT_KEYCLOAK_CLIENT_SECRET:}
spring.ai.openai.base-url=https://example.openai.azure.com/openai/v1/
spring.ai.openai.api-key=new-synthetic-key
spring.ai.openai.chat.model=test-model
'@
        [IO.File]::WriteAllText($properties, $source)
        [IO.File]::WriteAllText((Join-Path $root 'Common.ps1'), '')
        [IO.File]::WriteAllText((Join-Path $root 'Start-Application.ps1'), 'original-launcher')
        [IO.File]::WriteAllText((Join-Path $root 'ServiceConfiguration.ps1'), 'original-module')
        [IO.File]::WriteAllText((Join-Path $root 'application.jar'), 'original-jar')
        $script:oldSettings = '{"ApplicationUrl":"http://127.0.0.1:8080","ReadinessTimeoutSeconds":1,"AdminChatEnabled":false}'
        [IO.File]::WriteAllText((Join-Path $root 'settings.json'), $oldSettings)
        [IO.File]::WriteAllBytes((Join-Path $root 'private\credentials.bin'),
            (Protect-PrimeRootText '{"DatabasePassword":"db-test-only","KeycloakClientSecret":"oidc-test-only"}'))
        $script:oldKey = Protect-PrimeRootText 'old-synthetic-key'
        [IO.File]::WriteAllBytes((Join-Path $root 'private\azure-openai.bin'), $oldKey)
        New-TestApplicationJar $jar $safeProperties
        $script:serviceState = 'Running'
        $script:startMode = 'Manual'
        $script:actions = @()
        $script:healthCalls = 0
        $script:failHealth = $false
        $script:failStop = $false
        $script:backupFailure = $null
        Mock Get-CimInstance {
            [pscustomobject]@{ PathName = (Join-Path $root 'PrimeRootApplication.exe')
                State = $script:serviceState; StartMode = $script:startMode }
        }
        Mock Get-Service { [pscustomobject]@{ Status = $script:serviceState } }
        Mock Set-Service { param($Name, $StartupType) $script:startMode = $StartupType }
        Mock Set-Acl { }
        Mock Get-NetTCPConnection { }
        Mock Copy-Item {
            param($LiteralPath, $Destination, [switch]$Force)
            if ($LiteralPath -eq (Join-Path $root 'application.jar') -and $script:backupFailure) {
                [IO.File]::WriteAllText($Destination, 'partial-backup')
                if ($script:backupFailure -eq 'throw') { throw 'Synthetic disk-full failure' }
                return
            }
            [IO.File]::Copy($LiteralPath, $Destination, [bool]$Force)
        }
        Mock Get-StartupSettings { Get-Content -LiteralPath (Join-Path $root 'settings.json') -Raw | ConvertFrom-Json }
        Mock Invoke-OwnedService {
            param($Name, $Action)
            $script:actions += $Action
            $script:serviceState = if ($Action -eq 'start') { 'Running' } else { 'Stopped' }
            if ($Action -eq 'stop' -and $script:failStop) {
                $script:failStop = $false
                throw 'Synthetic failure after stopping'
            }
        }
        Mock Wait-Ready {
            $script:healthCalls++
            if ($script:failHealth -and $script:healthCalls -eq 1) { throw 'Synthetic health failure' }
        }
    }

    It 'rejects an unsafe JAR before stopping or changing the service' {
        $unsafe = Join-Path $root 'unsafe.jar'
        New-TestApplicationJar $unsafe ($safeProperties + "`nspring.datasource.password=synthetic-secret")
        { Invoke-PrimeRootServiceUpdate -StartupRoot $root -PropertiesPath $properties `
            -ApplicationJar $unsafe -ScriptRoot $PSScriptRoot } | Should Throw
        Assert-MockCalled Invoke-OwnedService -Times 0 -Exactly -Scope It
        Assert-MockCalled Set-Acl -Times 0 -Exactly -Scope It
        [IO.File]::ReadAllText((Join-Path $root 'application.jar')) | Should Be 'original-jar'
    }

    It 'validates configuration without writes before stopping the service' {
        [IO.File]::WriteAllText($properties, ($source -replace 'https://example', 'http://example'))
        { Invoke-PrimeRootServiceUpdate -StartupRoot $root -PropertiesPath $properties `
            -ScriptRoot $PSScriptRoot } | Should Throw
        Assert-MockCalled Invoke-OwnedService -Times 0 -Exactly -Scope It
        Assert-MockCalled Set-Acl -Times 0 -Exactly -Scope It
        [IO.File]::ReadAllText((Join-Path $root 'settings.json')) | Should Be $oldSettings
        @(Get-ChildItem -LiteralPath (Join-Path $root 'private') -Filter '*backup*').Count | Should Be 0
    }

    It 'does not restore a partial backup or interrupt the service when backup copying fails' {
        $script:backupFailure = 'throw'
        { Invoke-PrimeRootServiceUpdate -StartupRoot $root -PropertiesPath $properties `
            -ApplicationJar $jar -ScriptRoot $PSScriptRoot } | Should Throw
        [IO.File]::ReadAllText((Join-Path $root 'application.jar')) | Should Be 'original-jar'
        Assert-MockCalled Invoke-OwnedService -Times 0 -Exactly -Scope It
        Assert-MockCalled Copy-Item -Times 0 -Exactly -Scope It -ParameterFilter {
            $Destination -eq (Join-Path $root 'application.jar')
        }
        $script:serviceState | Should Be 'Running'
    }

    It 'rejects a completed but mismatching backup without replacing the installed JAR' {
        $script:backupFailure = 'corrupt'
        { Invoke-PrimeRootServiceUpdate -StartupRoot $root -PropertiesPath $properties `
            -ApplicationJar $jar -ScriptRoot $PSScriptRoot } | Should Throw
        [IO.File]::ReadAllText((Join-Path $root 'application.jar')) | Should Be 'original-jar'
        Assert-MockCalled Invoke-OwnedService -Times 0 -Exactly -Scope It
        $script:serviceState | Should Be 'Running'
    }

    It 'restores configuration, launcher, JAR and running state after combined deployment fails' {
        $handoff = Join-Path $root 'handoff.bin'
        [IO.File]::WriteAllBytes($handoff, (Protect-PrimeRootText $source))
        $script:failHealth = $true
        $failure = $null
        try {
            Invoke-PrimeRootServiceUpdate -StartupRoot $root -PropertiesPath $properties `
                -ProtectedConfigurationPath $handoff -ApplicationJar $jar -ScriptRoot $PSScriptRoot
        } catch { $failure = $_.Exception }
        $failure.Data['RollbackSucceeded'] | Should Be $true
        [IO.File]::ReadAllText($properties) | Should Be $source
        [IO.File]::ReadAllText((Join-Path $root 'settings.json')) | Should Be $oldSettings
        [IO.File]::ReadAllText((Join-Path $root 'Start-Application.ps1')) | Should Be 'original-launcher'
        [IO.File]::ReadAllText((Join-Path $root 'ServiceConfiguration.ps1')) | Should Be 'original-module'
        [IO.File]::ReadAllText((Join-Path $root 'application.jar')) | Should Be 'original-jar'
        [Convert]::ToBase64String([IO.File]::ReadAllBytes((Join-Path $root 'private\azure-openai.bin'))) |
            Should Be ([Convert]::ToBase64String($oldKey))
        $script:serviceState | Should Be 'Running'
        $script:startMode | Should Be 'Manual'
        ($script:actions -join ',') | Should Be 'stop,start,stop,start'
    }

    It 'leaves an originally stopped service stopped when deployment fails' {
        $script:serviceState = 'Stopped'
        $script:failHealth = $true
        { Invoke-PrimeRootServiceUpdate -StartupRoot $root -PropertiesPath $properties `
            -ApplicationJar $jar -ScriptRoot $PSScriptRoot } | Should Throw
        $script:serviceState | Should Be 'Stopped'
        $script:startMode | Should Be 'Manual'
        [IO.File]::ReadAllText((Join-Path $root 'application.jar')) | Should Be 'original-jar'
        ($script:actions -join ',') | Should Be 'start,stop'
    }

    It 'removes newly introduced configuration files when rolling back' {
        Remove-Item -LiteralPath (Join-Path $root 'ServiceConfiguration.ps1')
        Remove-Item -LiteralPath (Join-Path $root 'private\azure-openai.bin')
        $handoff = Join-Path $root 'handoff.bin'
        [IO.File]::WriteAllBytes($handoff, (Protect-PrimeRootText $source))
        $script:failHealth = $true
        { Invoke-PrimeRootServiceUpdate -StartupRoot $root -PropertiesPath $properties `
            -ProtectedConfigurationPath $handoff -ApplicationJar $jar -ScriptRoot $PSScriptRoot } | Should Throw
        (Test-Path -LiteralPath (Join-Path $root 'ServiceConfiguration.ps1')) | Should Be $false
        (Test-Path -LiteralPath (Join-Path $root 'private\azure-openai.bin')) | Should Be $false
        $script:serviceState | Should Be 'Running'
    }

    It 'preserves running and stopped states for configuration-only updates' {
        foreach ($initial in @('Running', 'Stopped')) {
            $script:serviceState = $initial
            $result = Invoke-PrimeRootServiceUpdate -StartupRoot $root -PropertiesPath $properties `
                -ScriptRoot $PSScriptRoot
            $result.Success | Should Be $true
            $script:serviceState | Should Be $initial
            $script:startMode | Should Be 'Manual'
        }
    }

    It 'recovers the running state even when stop reports failure after stopping' {
        $script:failStop = $true
        { Invoke-PrimeRootServiceUpdate -StartupRoot $root -PropertiesPath $properties `
            -ApplicationJar $jar -ScriptRoot $PSScriptRoot } | Should Throw
        $script:serviceState | Should Be 'Running'
        ($script:actions -join ',') | Should Be 'stop,start'
    }

    It 'successfully deploys a validated JAR and verifies health' {
        $result = Invoke-PrimeRootServiceUpdate -StartupRoot $root -PropertiesPath $properties `
            -ApplicationJar $jar -ScriptRoot $PSScriptRoot
        $result.Success | Should Be $true
        $script:serviceState | Should Be 'Running'
        $script:startMode | Should Be 'Automatic'
        (Get-FileHash (Join-Path $root 'application.jar')).Hash | Should Be (Get-FileHash $jar).Hash
        Assert-MockCalled Wait-Ready -Times 1 -Exactly -Scope It
    }
}
