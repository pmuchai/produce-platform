function Get-PrimeRootPropertyValue {
    param([string]$Text, [string]$Name)
    $match = [regex]::Match($Text, '(?m)^[ \t]*' + [regex]::Escape($Name) + '[ \t]*=[ \t]*([^\r\n]*)')
    if (-not $match.Success) { return '' }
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
    $replacements = [ordered]@{
        'spring.datasource.password' = '${DB_PASSWORD:}'
        'spring.security.oauth2.client.registration.keycloak.client-secret' = '${KEYCLOAK_CLIENT_SECRET:}'
        'platform.chat.enabled' = '${PLATFORM_CHAT_ENABLED:false}'
        'spring.ai.openai.base-url' = '${AZURE_OPENAI_BASE_URL:}'
        'spring.ai.openai.api-key' = '${AZURE_OPENAI_API_KEY:}'
        'spring.ai.openai.chat.model' = '${AZURE_OPENAI_DEPLOYMENT:}'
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

function Import-PrimeRootChatSettings {
    param([string]$PropertiesPath, [string]$StartupRoot, [string]$RepositoryRoot, [string]$ProtectedConfigurationPath)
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
    $oldSettings = [IO.File]::ReadAllText($settingsPath)
    $settings = $oldSettings | ConvertFrom-Json
    $endpoint = Get-PrimeRootPropertyValue $source 'spring.ai.openai.base-url'
    $deployment = Get-PrimeRootPropertyValue $source 'spring.ai.openai.chat.model'
    $key = Get-PrimeRootPropertyValue $source 'spring.ai.openai.api-key'
    if (-not $endpoint) { $endpoint = $settings.AzureOpenAiBaseUrl }
    if (-not $deployment) { $deployment = $settings.AzureOpenAiDeployment }
    $oldKey = if (Test-Path -LiteralPath $keyPath) { [IO.File]::ReadAllBytes($keyPath) } else { $null }
    if (-not $key -and $oldKey) { $key = Unprotect-PrimeRootText $oldKey }
    $uri = $null
    if (-not [Uri]::TryCreate($endpoint, [UriKind]::Absolute, [ref]$uri) -or
        $uri.Scheme -ne 'https' -or $uri.UserInfo -or $uri.Query -or $uri.Fragment -or
        $uri.AbsolutePath.TrimEnd('/') -ne '/openai/v1' -or
        [string]::IsNullOrWhiteSpace($deployment) -or [string]::IsNullOrWhiteSpace($key)) {
        throw 'Provide an HTTPS Azure v1 endpoint, deployment name and API key before sanitizing.'
    }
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
    }
    return [pscustomobject]@{ PreviouslyCommittedCredentialFields = @($exposed) }
}

function Clear-PrimeRootAzureEnvironment {
    foreach ($name in @('AZURE_OPENAI_BASE_URL', 'AZURE_OPENAI_API_KEY', 'AZURE_OPENAI_DEPLOYMENT',
        'SPRING_AI_OPENAI_BASEURL', 'SPRING_AI_OPENAI_BASE_URL', 'SPRING_AI_OPENAI_APIKEY',
        'SPRING_AI_OPENAI_API_KEY', 'SPRING_AI_OPENAI_CHAT_MODEL', 'PLATFORM_CHAT_ENABLED')) {
        [Environment]::SetEnvironmentVariable($name, $null, 'Process')
    }
}

function Set-PrimeRootAzureEnvironment {
    param($Settings, [string]$StartupRoot)
    Clear-PrimeRootAzureEnvironment
    $env:PLATFORM_CHAT_ENABLED = 'false'
    if ($Settings.AdminChatEnabled -ne $true) { return }
    $keyPath = Join-Path $StartupRoot 'private\azure-openai.bin'
    if (-not $Settings.AzureOpenAiBaseUrl -or -not $Settings.AzureOpenAiDeployment -or
        -not (Test-Path -LiteralPath $keyPath)) {
        throw 'Enabled admin chat requires its service settings and protected Azure API key.'
    }
    $key = Unprotect-PrimeRootText ([IO.File]::ReadAllBytes($keyPath))
    if ([string]::IsNullOrWhiteSpace($key)) { throw 'The protected Azure API key is empty.' }
    $env:AZURE_OPENAI_BASE_URL = $env:SPRING_AI_OPENAI_BASEURL = $env:SPRING_AI_OPENAI_BASE_URL = $Settings.AzureOpenAiBaseUrl
    $env:AZURE_OPENAI_DEPLOYMENT = $env:SPRING_AI_OPENAI_CHAT_MODEL = $Settings.AzureOpenAiDeployment
    $env:AZURE_OPENAI_API_KEY = $env:SPRING_AI_OPENAI_APIKEY = $env:SPRING_AI_OPENAI_API_KEY = $key
    $env:PLATFORM_CHAT_ENABLED = 'true'
    $key = $null
}
