[CmdletBinding()]
param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]] $MavenArguments
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$envPath = Join-Path $projectRoot '.env'
$mavenWrapper = Join-Path $projectRoot 'mvnw.cmd'

if (-not (Test-Path -LiteralPath $envPath)) {
    throw "Không tìm thấy file .env: $envPath"
}

if (-not (Test-Path -LiteralPath $mavenWrapper)) {
    throw "Không tìm thấy Maven Wrapper: $mavenWrapper"
}

# Biến đặt ở lần chạy trước trong cùng cửa sổ PowerShell vẫn còn: dòng đã xóa khỏi .env (vd SEPAY_SUCCESS_URL cũ trỏ
# localhost) sẽ đè lên giá trị mặc định. Xóa hết các biến lần trước đã nạp rồi mới nạp lại .env.
$loadedKeysVar = 'SSLOS_DOTENV_KEYS'
$previousKeys = [Environment]::GetEnvironmentVariable($loadedKeysVar, 'Process')
# Các URL nay mặc định theo CUSTOMER_WEB_URL: xóa cả khi còn sót từ bản script cũ (chưa ghi danh sách biến).
$defaultedKeys = 'PAYOS_RETURN_URL,PAYOS_CANCEL_URL,SEPAY_SUCCESS_URL,SEPAY_ERROR_URL,SEPAY_CANCEL_URL,' +
    'SEPAY_PUBLIC_BASE_URL,PASSWORD_RESET_URL,EMAIL_VERIFY_URL'
$previousKeys = if ($previousKeys) { "$previousKeys,$defaultedKeys" } else { $defaultedKeys }
if ($previousKeys) {
    foreach ($key in $previousKeys.Split(',')) {
        if ($key) {
            [Environment]::SetEnvironmentVariable($key, $null, 'Process')
        }
    }
}
$loadedKeys = New-Object System.Collections.Generic.List[string]

Get-Content -LiteralPath $envPath | ForEach-Object {
    $line = $_.Trim()

    if ([string]::IsNullOrWhiteSpace($line) -or $line.StartsWith('#')) {
        return
    }

    $separatorIndex = $line.IndexOf('=')
    if ($separatorIndex -lt 1) {
        throw "Dòng .env không hợp lệ: $line"
    }

    $name = $line.Substring(0, $separatorIndex).Trim()
    $value = $line.Substring($separatorIndex + 1).Trim()

    if (($value.StartsWith('"') -and $value.EndsWith('"')) -or
        ($value.StartsWith("'") -and $value.EndsWith("'"))) {
        $value = $value.Substring(1, $value.Length - 2)
    }

    [Environment]::SetEnvironmentVariable($name, $value, 'Process')
    $loadedKeys.Add($name)
}
[Environment]::SetEnvironmentVariable($loadedKeysVar, ($loadedKeys -join ','), 'Process')

Push-Location $projectRoot
try {
    & $mavenWrapper 'spring-boot:run' @MavenArguments
    if ($LASTEXITCODE -ne 0) {
        exit $LASTEXITCODE
    }
}
finally {
    Pop-Location
}
