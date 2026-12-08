function Assert-PrimeRootSimpleProperties {
    param([string]$Text)
    if ($Text -match '\r(?!\n)') {
        throw 'Configuration migration does not support bare CR line separators. Source properties were not changed.'
    }
    foreach ($line in [regex]::Split($Text, '\r\n|\n|\r')) {
        if ($line -match '^[ \t\f]*(?:[#!]|$)') { continue }
        if ($line -notmatch '^[ \t]*[A-Za-z0-9_.-]+[ \t]*=' -or $line.Contains('\')) {
            throw 'Configuration migration requires single-line literal property keys with = separators and no backslash escapes. Source properties were not changed.'
        }
    }
}

function Get-PrimeRootPropertyValue {
    param([string]$Text, [string]$Name)
    Assert-PrimeRootSimpleProperties $Text
    $matches = [regex]::Matches($Text, '(?m)^[ \t]*' + [regex]::Escape($Name) + '[ \t]*=[ \t]*([^\r\n]*)')
    if (-not $matches.Count) { return '' }
    $match = $matches[$matches.Count - 1]
    $value = $match.Groups[1].Value.Trim()
    $placeholder = [regex]::Match($value, '^\$\{([A-Z][A-Z0-9_]*)(?::(.*))?\}$')
    if ($placeholder.Success) {
        $inherited = [Environment]::GetEnvironmentVariable($placeholder.Groups[1].Value, 'Process')
        if ($null -ne $inherited) { return $inherited }
        return $placeholder.Groups[2].Value
    }
    return $value
}

function ConvertTo-PrimeRootPublicProperties {
    param([string]$Text)
    Assert-PrimeRootSimpleProperties $Text
    foreach ($name in @('DB_URL', 'DB_USERNAME', 'KEYCLOAK_CLIENT_ID', 'KEYCLOAK_ISSUER_URI',
        'SESSION_COOKIE_SECURE', 'BOOTSTRAP_ADMIN_ENABLED', 'INVENTORY_CURRENCY')) {
        $Text = $Text.Replace('${' + $name + ':', '${PRIMEROOT_' + $name + ':')
        $Text = $Text.Replace('${' + $name + '}', '${PRIMEROOT_' + $name + '}')
    }
    $replacements = [ordered]@{
        'spring.datasource.password' = '${PRIMEROOT_DB_PASSWORD:}'
        'spring.security.oauth2.client.registration.keycloak.client-secret' = '${PRIMEROOT_KEYCLOAK_CLIENT_SECRET:}'
        'platform.chat.enabled' = '${PRIMEROOT_CHAT_ENABLED:false}'
        'spring.ai.openai.base-url' = '${PRIMEROOT_AZURE_OPENAI_BASE_URL:}'
        'spring.ai.openai.api-key' = '${PRIMEROOT_AZURE_OPENAI_API_KEY:}'
        'spring.ai.openai.chat.model' = '${PRIMEROOT_AZURE_OPENAI_DEPLOYMENT:}'
        'logging.level.org.springframework.security.oauth2' = 'INFO'
        'logging.level.org.springframework.security' = 'INFO'
    }
    foreach ($entry in $replacements.GetEnumerator()) {
        $pattern = '(?m)^[ \t]*' + [regex]::Escape($entry.Key) + '[ \t]*=[^\r\n]*'
        if ([regex]::IsMatch($Text, $pattern)) {
            $replacement = $entry.Key + '=' + $entry.Value
            $Text = [regex]::Replace($Text, $pattern, [Text.RegularExpressions.MatchEvaluator]{
                param($match)
                return $replacement
            })
        } elseif ($entry.Key -notlike 'logging.*') {
            $Text = $Text.TrimEnd() + "`r`n" + $entry.Key + '=' + $entry.Value + "`r`n"
        }
    }
    return $Text
}

function Protect-PrimeRootText {
    param([string]$Text)
    Add-Type -AssemblyName System.Security
    $bytes = [Text.Encoding]::UTF8.GetBytes($Text)
    try {
        return ,([Security.Cryptography.ProtectedData]::Protect($bytes, $null,
            [Security.Cryptography.DataProtectionScope]::LocalMachine))
    } finally {
        [Array]::Clear($bytes, 0, $bytes.Length)
    }
}

function Unprotect-PrimeRootText {
    param([byte[]]$Bytes)
    Add-Type -AssemblyName System.Security
    $plain = [Security.Cryptography.ProtectedData]::Unprotect($Bytes, $null,
        [Security.Cryptography.DataProtectionScope]::LocalMachine)
    try {
        return [Text.Encoding]::UTF8.GetString($plain)
    } finally {
        [Array]::Clear($plain, 0, $plain.Length)
    }
}

function Assert-PrimeRootAzureSettings {
    param([string]$Endpoint, [string]$Deployment, [string]$Key)
    $uri = $null
    if (-not [Uri]::TryCreate($Endpoint, [UriKind]::Absolute, [ref]$uri) -or
        $uri.Scheme -ne 'https' -or $uri.UserInfo -or $uri.Query -or $uri.Fragment -or
        $uri.AbsolutePath.TrimEnd('/') -ne '/openai/v1' -or
        [string]::IsNullOrWhiteSpace($Deployment) -or [string]::IsNullOrWhiteSpace($Key)) {
        throw 'Provide an HTTPS Azure v1 endpoint, deployment name and API key before sanitizing.'
    }
}

function New-PrimeRootConfigurationHandoff {
    param([string]$Source)
    $configuration = [ordered]@{
        Format = 'PrimeRootConfiguration'
        Version = 1
        ApplicationProperties = $Source
        AzureOpenAiBaseUrl = Get-PrimeRootPropertyValue $Source 'spring.ai.openai.base-url'
        AzureOpenAiDeployment = Get-PrimeRootPropertyValue $Source 'spring.ai.openai.chat.model'
        AzureOpenAiApiKey = Get-PrimeRootPropertyValue $Source 'spring.ai.openai.api-key'
    }
    Assert-PrimeRootAzureSettings $configuration.AzureOpenAiBaseUrl $configuration.AzureOpenAiDeployment $configuration.AzureOpenAiApiKey
    return ($configuration | ConvertTo-Json -Compress)
}

function Read-PrimeRootConfigurationHandoff {
    param([string]$Text)
    if (-not $Text.TrimStart().StartsWith('{')) { return $null }
    $configuration = $Text | ConvertFrom-Json
    if ($configuration.Format -cne 'PrimeRootConfiguration' -or $configuration.Version -ne 1 -or
        -not $configuration.ApplicationProperties) {
        throw 'The protected configuration handoff format is unsupported.'
    }
    Assert-PrimeRootSimpleProperties $configuration.ApplicationProperties
    Assert-PrimeRootAzureSettings $configuration.AzureOpenAiBaseUrl $configuration.AzureOpenAiDeployment $configuration.AzureOpenAiApiKey
    return $configuration
}

function Import-PrimeRootChatSettings {
    param([string]$PropertiesPath, [string]$StartupRoot, [string]$RepositoryRoot,
        [string]$ProtectedConfigurationPath, [switch]$ValidateOnly)
    $private = Join-Path $StartupRoot 'private'
    $settingsPath = Join-Path $StartupRoot 'settings.json'
    $keyPath = Join-Path $private 'azure-openai.bin'
    $credentialsPath = Join-Path $private 'credentials.bin'
    if (-not (Test-Path -LiteralPath $credentialsPath)) {
        throw 'Configure the existing database and Keycloak service credentials first.'
    }
    $existingCredentials = Unprotect-PrimeRootText ([IO.File]::ReadAllBytes($credentialsPath)) | ConvertFrom-Json
    if (-not $existingCredentials.DatabasePassword -or -not $existingCredentials.KeycloakClientSecret) {
        throw 'The existing service credential store is incomplete.'
    }
    $destinationSource = [IO.File]::ReadAllText($PropertiesPath)
    $source = if ($ProtectedConfigurationPath) {
        Unprotect-PrimeRootText ([IO.File]::ReadAllBytes($ProtectedConfigurationPath))
    } else { $destinationSource }
    $handoff = if ($ProtectedConfigurationPath) { Read-PrimeRootConfigurationHandoff $source } else { $null }
    if ($handoff) { $source = $handoff.ApplicationProperties }
    $oldSettings = [IO.File]::ReadAllText($settingsPath)
    $settings = $oldSettings | ConvertFrom-Json
    $endpoint = if ($handoff) { $handoff.AzureOpenAiBaseUrl } else { Get-PrimeRootPropertyValue $source 'spring.ai.openai.base-url' }
    $deployment = if ($handoff) { $handoff.AzureOpenAiDeployment } else { Get-PrimeRootPropertyValue $source 'spring.ai.openai.chat.model' }
    $key = if ($handoff) { $handoff.AzureOpenAiApiKey } else { Get-PrimeRootPropertyValue $source 'spring.ai.openai.api-key' }
    if (-not $endpoint) { $endpoint = $settings.AzureOpenAiBaseUrl }
    if (-not $deployment) { $deployment = $settings.AzureOpenAiDeployment }
    $oldKey = if (Test-Path -LiteralPath $keyPath) { [IO.File]::ReadAllBytes($keyPath) } else { $null }
    if (-not $key -and $oldKey) { $key = Unprotect-PrimeRootText $oldKey }
    Assert-PrimeRootAzureSettings $endpoint $deployment $key
    $exposed = @()
    if ($RepositoryRoot) {
        $history = (& git -C $RepositoryRoot log --all -p --format= -- src/main/resources/application.properties) -join "`n"
        if ($LASTEXITCODE -ne 0) { throw 'Unable to check the configuration Git history.' }
        foreach ($candidate in @{
            DatabasePassword = $existingCredentials.DatabasePassword
            KeycloakClientSecret = $existingCredentials.KeycloakClientSecret
            AzureOpenAiApiKey = $key
        }.GetEnumerator()) {
            if ($candidate.Value -and $history.Contains([string]$candidate.Value)) { $exposed += $candidate.Key }
        }
        $history = $null
    }
    $public = ConvertTo-PrimeRootPublicProperties $destinationSource
    $settings | Add-Member NoteProperty AdminChatEnabled $true -Force
    $settings | Add-Member NoteProperty AzureOpenAiBaseUrl $endpoint -Force
    $settings | Add-Member NoteProperty AzureOpenAiDeployment $deployment -Force
    if ($ValidateOnly) {
        return [pscustomobject]@{ PreviouslyCommittedCredentialFields = @($exposed) }
    }
    $backup = @{
        ApplicationProperties = $destinationSource
        ImportedConfiguration = $source
        Settings = $oldSettings
        PreviousAzureKey = if ($oldKey) { [Convert]::ToBase64String($oldKey) } else { $null }
    } | ConvertTo-Json -Depth 10 -Compress
    $backupPath = Join-Path $private ('configuration-backup-' + [Guid]::NewGuid().ToString('N') + '.bin')
    [IO.File]::WriteAllBytes($backupPath, (Protect-PrimeRootText $backup))
    try {
        [IO.File]::WriteAllBytes($keyPath, (Protect-PrimeRootText $key))
        [IO.File]::WriteAllText($settingsPath, ($settings | ConvertTo-Json -Depth 10),
            (New-Object Text.UTF8Encoding($false)))
        [IO.File]::WriteAllText($PropertiesPath, $public, (New-Object Text.UTF8Encoding($false)))
    } catch {
        [IO.File]::WriteAllText($settingsPath, $oldSettings, (New-Object Text.UTF8Encoding($false)))
        [IO.File]::WriteAllText($PropertiesPath, $destinationSource, (New-Object Text.UTF8Encoding($false)))
        if ($oldKey) {
            [IO.File]::WriteAllBytes($keyPath, $oldKey)
        } elseif (Test-Path -LiteralPath $keyPath) {
            Remove-Item -LiteralPath $keyPath
        }
        throw 'Configuration migration failed; the original configuration was restored.'
    } finally {
        $existingCredentials = $null
        $source = $null
        $destinationSource = $null
        $backup = $null
        $key = $null
        $handoff = $null
    }
    return [pscustomobject]@{ PreviouslyCommittedCredentialFields = @($exposed) }
}

function Clear-PrimeRootConnectionEnvironment {
    foreach ($name in @('DB_URL', 'DB_USERNAME', 'DB_PASSWORD', 'KEYCLOAK_ISSUER_URI',
        'KEYCLOAK_CLIENT_ID', 'KEYCLOAK_CLIENT_SECRET', 'PRIMEROOT_DB_URL', 'PRIMEROOT_DB_USERNAME',
        'PRIMEROOT_DB_PASSWORD', 'PRIMEROOT_KEYCLOAK_ISSUER_URI', 'PRIMEROOT_KEYCLOAK_CLIENT_ID',
        'PRIMEROOT_KEYCLOAK_CLIENT_SECRET', 'SPRING_DATASOURCE_URL', 'SPRING_DATASOURCE_USERNAME',
        'SPRING_DATASOURCE_PASSWORD', 'SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_KEYCLOAK_ISSUERURI',
        'SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_KEYCLOAK_ISSUER_URI',
        'SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KEYCLOAK_CLIENTID',
        'SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KEYCLOAK_CLIENT_ID',
        'SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KEYCLOAK_CLIENTSECRET',
        'SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KEYCLOAK_CLIENT_SECRET')) {
        [Environment]::SetEnvironmentVariable($name, $null, 'Process')
    }
}

function Set-PrimeRootConnectionEnvironment {
    param($Settings, $Secrets)
    Clear-PrimeRootConnectionEnvironment
    $env:PRIMEROOT_DB_URL = $Settings.DatabaseUrl
    $env:PRIMEROOT_DB_USERNAME = $Settings.DatabaseUsername
    $env:PRIMEROOT_DB_PASSWORD = $Secrets.DatabasePassword
    $env:PRIMEROOT_KEYCLOAK_ISSUER_URI = $Settings.KeycloakIssuer
    $env:PRIMEROOT_KEYCLOAK_CLIENT_ID = $Settings.KeycloakClientId
    $env:PRIMEROOT_KEYCLOAK_CLIENT_SECRET = $Secrets.KeycloakClientSecret
}

function Clear-PrimeRootAzureEnvironment {
    foreach ($name in @('AZURE_OPENAI_BASE_URL', 'AZURE_OPENAI_API_KEY', 'AZURE_OPENAI_DEPLOYMENT',
        'SPRING_AI_OPENAI_BASEURL', 'SPRING_AI_OPENAI_BASE_URL', 'SPRING_AI_OPENAI_APIKEY',
        'SPRING_AI_OPENAI_API_KEY', 'SPRING_AI_OPENAI_CHAT_MODEL', 'PLATFORM_CHAT_ENABLED',
        'PRIMEROOT_AZURE_OPENAI_BASE_URL', 'PRIMEROOT_AZURE_OPENAI_API_KEY',
        'PRIMEROOT_AZURE_OPENAI_DEPLOYMENT', 'PRIMEROOT_CHAT_ENABLED')) {
        [Environment]::SetEnvironmentVariable($name, $null, 'Process')
    }
}

function Set-PrimeRootAzureEnvironment {
    param($Settings, [string]$StartupRoot)
    Clear-PrimeRootAzureEnvironment
    $env:PRIMEROOT_CHAT_ENABLED = 'false'
    if ($Settings.AdminChatEnabled -ne $true) { return }
    $keyPath = Join-Path $StartupRoot 'private\azure-openai.bin'
    if (-not $Settings.AzureOpenAiBaseUrl -or -not $Settings.AzureOpenAiDeployment -or
        -not (Test-Path -LiteralPath $keyPath)) {
        throw 'Enabled admin chat requires its service settings and protected Azure API key.'
    }
    $key = Unprotect-PrimeRootText ([IO.File]::ReadAllBytes($keyPath))
    if ([string]::IsNullOrWhiteSpace($key)) { throw 'The protected Azure API key is empty.' }
    $env:PRIMEROOT_AZURE_OPENAI_BASE_URL = $Settings.AzureOpenAiBaseUrl
    $env:PRIMEROOT_AZURE_OPENAI_DEPLOYMENT = $Settings.AzureOpenAiDeployment
    $env:PRIMEROOT_AZURE_OPENAI_API_KEY = $key
    $env:PRIMEROOT_CHAT_ENABLED = 'true'
    $key = $null
}
