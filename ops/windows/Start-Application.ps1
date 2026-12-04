. "$PSScriptRoot\Common.ps1"
. "$PSScriptRoot\ServiceConfiguration.ps1"
try {
    $settings = Get-StartupSettings
    Wait-Ready -Url "$($settings.KeycloakIssuer)/.well-known/openid-configuration" `
        -ExpectedIssuer $settings.KeycloakIssuer -TimeoutSeconds $settings.ReadinessTimeoutSeconds
    Add-Type -AssemblyName System.Security
    $bytes = [Security.Cryptography.ProtectedData]::Unprotect(
        [IO.File]::ReadAllBytes((Join-Path $PSScriptRoot 'private\credentials.bin')), $null,
        [Security.Cryptography.DataProtectionScope]::LocalMachine)
    try {
        $secrets = [Text.Encoding]::UTF8.GetString($bytes) | ConvertFrom-Json
        $env:DB_PASSWORD = $secrets.DatabasePassword
        $env:KEYCLOAK_CLIENT_SECRET = $secrets.KeycloakClientSecret
    } finally {
        [Array]::Clear($bytes, 0, $bytes.Length)
        $secrets = $null
    }
    $env:DB_URL = $settings.DatabaseUrl
    $env:DB_USERNAME = $settings.DatabaseUsername
    $env:KEYCLOAK_ISSUER_URI = $settings.KeycloakIssuer
    $env:KEYCLOAK_CLIENT_ID = $settings.KeycloakClientId
    $env:JAVA_HOME = $settings.JavaHome
    $env:SERVER_ADDRESS = '127.0.0.1'
    $env:SERVER_PORT = '8080'
    $env:SERVER_SERVLET_SESSION_COOKIE_SECURE = 'false'
    Set-PrimeRootAzureEnvironment -Settings $settings -StartupRoot $PSScriptRoot
    Set-Location -LiteralPath $PSScriptRoot
    & "$($settings.JavaHome)\bin\java.exe" -jar "$PSScriptRoot\application.jar"
    exit $LASTEXITCODE
} catch {
    Write-Error 'Prime Root startup failed. Check the service settings and protected credential files.'
    exit 1
} finally {
    Remove-Item Env:DB_PASSWORD, Env:KEYCLOAK_CLIENT_SECRET -ErrorAction SilentlyContinue
    Clear-PrimeRootAzureEnvironment
}
