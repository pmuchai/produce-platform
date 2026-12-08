. "$PSScriptRoot\ServiceConfiguration.ps1"

Describe 'Prime Root protected Windows service configuration' {
    BeforeEach {
        $script:environmentBefore = @{}
        $script:environmentPattern = '^(PRIMEROOT_|DB_|KEYCLOAK_|SPRING_DATASOURCE_|SPRING_SECURITY_OAUTH2_CLIENT_|AZURE_OPENAI_|SPRING_AI_OPENAI_|PLATFORM_CHAT_ENABLED$)'
        foreach ($item in (Get-ChildItem Env: | Where-Object Name -Match $environmentPattern)) {
            $script:environmentBefore[$item.Name] = $item.Value
        }
        Clear-PrimeRootConnectionEnvironment
        Clear-PrimeRootAzureEnvironment
        $script:root = Join-Path $TestDrive ([Guid]::NewGuid().ToString('N'))
        $null = New-Item -ItemType Directory -Path (Join-Path $root 'private') -Force
        $script:properties = Join-Path $root 'application.properties'
        $script:source = @'
spring.datasource.url=${DB_URL:jdbc:postgresql://localhost/primeroot_platform}
spring.datasource.password=${DB_PASSWORD:database-test-only}
spring.security.oauth2.client.registration.keycloak.client-secret=${KEYCLOAK_CLIENT_SECRET:keycloak-test-only}
platform.chat.enabled=true
spring.ai.openai.base-url=${AZURE_OPENAI_BASE_URL:https://example.openai.azure.com/openai/v1/}
spring.ai.openai.api-key=${AZURE_OPENAI_API_KEY:azure-test-only-key}
spring.ai.openai.chat.model=${AZURE_OPENAI_DEPLOYMENT:test-deployment}
logging.level.org.springframework.security=DEBUG
'@
        [IO.File]::WriteAllText($properties, $source)
        [IO.File]::WriteAllText((Join-Path $root 'settings.json'), '{"DatabaseUsername":"primeroot_app"}')
        $script:credentials = Protect-PrimeRootText '{"DatabasePassword":"existing-db-test-only","KeycloakClientSecret":"existing-oidc-test-only"}'
        [IO.File]::WriteAllBytes((Join-Path $root 'private\credentials.bin'), $credentials)
    }
    AfterEach {
        foreach ($item in (Get-ChildItem Env: | Where-Object Name -Match $environmentPattern)) {
            [Environment]::SetEnvironmentVariable($item.Name, $null, 'Process')
        }
        foreach ($name in $environmentBefore.Keys) {
            [Environment]::SetEnvironmentVariable($name, $environmentBefore[$name], 'Process')
        }
    }

    It 'moves the Azure key to DPAPI storage and removes real fallbacks without changing existing credentials' {
        $null = Import-PrimeRootChatSettings $properties $root
        $public = [IO.File]::ReadAllText($properties)
        $public | Should Not Match 'database-test-only|keycloak-test-only|azure-test-only-key|example.openai.azure.com|test-deployment'
        $public.Contains('spring.datasource.password=${PRIMEROOT_DB_PASSWORD:}') | Should Be $true
        $public.Contains('spring.ai.openai.api-key=${PRIMEROOT_AZURE_OPENAI_API_KEY:}') | Should Be $true
        $public.Contains('platform.chat.enabled=${PRIMEROOT_CHAT_ENABLED:false}') | Should Be $true
        $public.Contains('logging.level.org.springframework.security=INFO') | Should Be $true
        $settings = Get-Content -LiteralPath (Join-Path $root 'settings.json') -Raw | ConvertFrom-Json
        $settings.AdminChatEnabled | Should Be $true
        $settings.AzureOpenAiDeployment | Should Be 'test-deployment'
        ($settings.PSObject.Properties.Name -contains 'AzureOpenAiApiKey') | Should Be $false
        $encrypted = [IO.File]::ReadAllBytes((Join-Path $root 'private\azure-openai.bin'))
        (Unprotect-PrimeRootText $encrypted) | Should Be 'azure-test-only-key'
        ([Text.Encoding]::UTF8.GetString($encrypted)).Contains('azure-test-only-key') | Should Be $false
        [Convert]::ToBase64String([IO.File]::ReadAllBytes((Join-Path $root 'private\credentials.bin'))) |
            Should Be ([Convert]::ToBase64String($credentials))
        $backup = Get-ChildItem -LiteralPath (Join-Path $root 'private') -Filter 'configuration-backup-*.bin'
        $recovered = Unprotect-PrimeRootText ([IO.File]::ReadAllBytes($backup.FullName)) | ConvertFrom-Json
        $recovered.ApplicationProperties | Should Be $source
    }

    It 'can be run again without losing the configured API key' {
        $null = Import-PrimeRootChatSettings $properties $root
        $null = Import-PrimeRootChatSettings $properties $root
        (Unprotect-PrimeRootText ([IO.File]::ReadAllBytes((Join-Path $root 'private\azure-openai.bin')))) |
            Should Be 'azure-test-only-key'
    }

    It 'imports an encrypted handoff after the source properties have already been sanitized' {
        $handoff = Join-Path $root 'handoff.bin'
        [IO.File]::WriteAllBytes($handoff, (Protect-PrimeRootText $source))
        [IO.File]::WriteAllText($properties, (ConvertTo-PrimeRootPublicProperties $source))
        $null = Import-PrimeRootChatSettings -PropertiesPath $properties -StartupRoot $root -ProtectedConfigurationPath $handoff
        (Unprotect-PrimeRootText ([IO.File]::ReadAllBytes((Join-Path $root 'private\azure-openai.bin')))) |
            Should Be 'azure-test-only-key'
        [IO.File]::ReadAllText($properties) | Should Not Match 'azure-test-only-key'
    }

    It 'rejects incomplete Azure configuration before changing files' {
        [IO.File]::WriteAllText($properties, ($source -replace '(?m)^spring.ai.openai.api-key=.*', 'spring.ai.openai.api-key='))
        $before = [IO.File]::ReadAllText($properties)
        { Import-PrimeRootChatSettings $properties $root } | Should Throw
        [IO.File]::ReadAllText($properties) | Should Be $before
        (Test-Path -LiteralPath (Join-Path $root 'private\azure-openai.bin')) | Should Be $false
    }

    It 'validates complete configuration without writing settings, keys or backups' {
        $before = [IO.File]::ReadAllText((Join-Path $root 'settings.json'))
        $null = Import-PrimeRootChatSettings -PropertiesPath $properties -StartupRoot $root -ValidateOnly
        [IO.File]::ReadAllText($properties) | Should Be $source
        [IO.File]::ReadAllText((Join-Path $root 'settings.json')) | Should Be $before
        (Test-Path -LiteralPath (Join-Path $root 'private\azure-openai.bin')) | Should Be $false
        @(Get-ChildItem -LiteralPath (Join-Path $root 'private') -Filter 'configuration-backup-*.bin').Count | Should Be 0
    }

    It 'rejects insecure endpoints without writing a key' {
        [IO.File]::WriteAllText($properties, ($source -replace 'https://example', 'http://example'))
        { Import-PrimeRootChatSettings $properties $root } | Should Throw
        (Test-Path -LiteralPath (Join-Path $root 'private\azure-openai.bin')) | Should Be $false
    }

    It 'sets only the intended service model settings rather than inherited project settings' {
        $null = Import-PrimeRootChatSettings $properties $root
        $env:AZURE_OPENAI_API_KEY = 'unrelated-test-only'
        $env:SPRING_AI_OPENAI_APIKEY = 'unrelated-spring-test-only'
        $settings = Get-Content -LiteralPath (Join-Path $root 'settings.json') -Raw | ConvertFrom-Json
        Set-PrimeRootAzureEnvironment $settings $root
        $env:PRIMEROOT_AZURE_OPENAI_API_KEY | Should Be 'azure-test-only-key'
        (Test-Path Env:AZURE_OPENAI_API_KEY) | Should Be $false
        (Test-Path Env:SPRING_AI_OPENAI_APIKEY) | Should Be $false
        $env:PRIMEROOT_AZURE_OPENAI_DEPLOYMENT | Should Be 'test-deployment'
        $env:PRIMEROOT_CHAT_ENABLED | Should Be 'true'
        Clear-PrimeRootAzureEnvironment
        (Test-Path Env:AZURE_OPENAI_API_KEY) | Should Be $false
    }

    It 'leaves chat disabled and removes unrelated credentials when service chat is off' {
        $env:AZURE_OPENAI_API_KEY = 'unrelated-test-only'
        Set-PrimeRootAzureEnvironment ([pscustomobject]@{ AdminChatEnabled = $false }) $root
        $env:PRIMEROOT_CHAT_ENABLED | Should Be 'false'
        (Test-Path Env:AZURE_OPENAI_API_KEY) | Should Be $false
    }

    It 'overrides inherited database and OIDC settings only in the launch process' {
        $conflicts = @('DB_URL', 'DB_USERNAME', 'DB_PASSWORD', 'KEYCLOAK_ISSUER_URI',
            'KEYCLOAK_CLIENT_ID', 'KEYCLOAK_CLIENT_SECRET', 'SPRING_DATASOURCE_URL',
            'SPRING_DATASOURCE_USERNAME', 'SPRING_DATASOURCE_PASSWORD',
            'SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_KEYCLOAK_ISSUERURI',
            'SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_KEYCLOAK_ISSUER_URI',
            'SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KEYCLOAK_CLIENTID',
            'SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KEYCLOAK_CLIENT_ID',
            'SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KEYCLOAK_CLIENTSECRET',
            'SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KEYCLOAK_CLIENT_SECRET')
        foreach ($name in $conflicts) {
            [Environment]::SetEnvironmentVariable($name, 'other-project-test-only', 'Process')
        }
        $env:PRIMEROOT_DB_URL = 'stale-project-test-only'
        $settings = [pscustomobject]@{
            DatabaseUrl = 'jdbc:postgresql://127.0.0.1:5432/primeroot_test'
            DatabaseUsername = 'service-test-user'
            KeycloakIssuer = 'http://localhost:8081/realms/test'
            KeycloakClientId = 'service-test-client'
        }
        $secrets = [pscustomobject]@{ DatabasePassword = 'db-test-only'; KeycloakClientSecret = 'oidc-test-only' }
        Set-PrimeRootConnectionEnvironment $settings $secrets
        foreach ($name in $conflicts) {
            [Environment]::GetEnvironmentVariable($name, 'Process') | Should BeNullOrEmpty
        }
        $env:PRIMEROOT_DB_URL | Should Be $settings.DatabaseUrl
        $env:PRIMEROOT_DB_USERNAME | Should Be $settings.DatabaseUsername
        $env:PRIMEROOT_DB_PASSWORD | Should Be $secrets.DatabasePassword
        $env:PRIMEROOT_KEYCLOAK_ISSUER_URI | Should Be $settings.KeycloakIssuer
        $env:PRIMEROOT_KEYCLOAK_CLIENT_ID | Should Be $settings.KeycloakClientId
        $env:PRIMEROOT_KEYCLOAK_CLIENT_SECRET | Should Be $secrets.KeycloakClientSecret
        Clear-PrimeRootConnectionEnvironment
        (Test-Path Env:PRIMEROOT_DB_PASSWORD) | Should Be $false
        (Test-Path Env:PRIMEROOT_KEYCLOAK_CLIENT_SECRET) | Should Be $false
    }
}
