. "$PSScriptRoot\ServiceConfiguration.ps1"

Describe 'Prime Root protected Windows service configuration' {
    BeforeEach {
        $script:environmentBefore = @{}
        foreach ($name in @('AZURE_OPENAI_BASE_URL', 'AZURE_OPENAI_API_KEY', 'AZURE_OPENAI_DEPLOYMENT',
            'SPRING_AI_OPENAI_BASEURL', 'SPRING_AI_OPENAI_BASE_URL', 'SPRING_AI_OPENAI_APIKEY',
            'SPRING_AI_OPENAI_API_KEY', 'SPRING_AI_OPENAI_CHAT_MODEL', 'PLATFORM_CHAT_ENABLED')) {
            $script:environmentBefore[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        }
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
        foreach ($name in $environmentBefore.Keys) {
            [Environment]::SetEnvironmentVariable($name, $environmentBefore[$name], 'Process')
        }
    }

    It 'moves the Azure key to DPAPI storage and removes real fallbacks without changing existing credentials' {
        $null = Import-PrimeRootChatSettings $properties $root
        $public = [IO.File]::ReadAllText($properties)
        $public | Should Not Match 'database-test-only|keycloak-test-only|azure-test-only-key|example.openai.azure.com|test-deployment'
        $public.Contains('spring.datasource.password=${DB_PASSWORD:}') | Should Be $true
        $public.Contains('spring.ai.openai.api-key=${AZURE_OPENAI_API_KEY:}') | Should Be $true
        $public.Contains('platform.chat.enabled=${PLATFORM_CHAT_ENABLED:false}') | Should Be $true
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
        $env:AZURE_OPENAI_API_KEY | Should Be 'azure-test-only-key'
        $env:SPRING_AI_OPENAI_APIKEY | Should Be 'azure-test-only-key'
        $env:AZURE_OPENAI_DEPLOYMENT | Should Be 'test-deployment'
        $env:PLATFORM_CHAT_ENABLED | Should Be 'true'
        Clear-PrimeRootAzureEnvironment
        (Test-Path Env:AZURE_OPENAI_API_KEY) | Should Be $false
    }

    It 'leaves chat disabled and removes unrelated credentials when service chat is off' {
        $env:AZURE_OPENAI_API_KEY = 'unrelated-test-only'
        Set-PrimeRootAzureEnvironment ([pscustomobject]@{ AdminChatEnabled = $false }) $root
        $env:PLATFORM_CHAT_ENABLED | Should Be 'false'
        (Test-Path Env:AZURE_OPENAI_API_KEY) | Should Be $false
    }
}
