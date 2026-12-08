[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$PrunsrvPath,

    [Parameter(Mandatory = $true)]
    [string]$JarPath,

    [string]$ServiceName = 'Opermand',

    [string]$InstallDir = $(Join-Path $env:ProgramFiles 'Opermand'),

    [string]$DataRoot = $(Join-Path $env:ProgramData 'Opermand'),

    [string]$JavaHome = $env:JAVA_HOME,

    [ValidateRange(1, 65535)]
    [int]$McpPort = 39124,

    [ValidateRange(1, 65535)]
    [int]$AdminPort = 39125
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Assert-SafeServiceName {
    param([Parameter(Mandatory = $true)][string]$Name)
    if ($Name -notmatch '^[A-Za-z0-9_-]{1,64}$') {
        throw "Invalid ServiceName '$Name'. Only ASCII letters, digits, '_' and '-' (1..64 chars) are allowed."
    }
}

function Assert-NoReparsePointChain {
    param([Parameter(Mandatory = $true)][string]$FullPath)
    $current = $FullPath
    while (-not [string]::IsNullOrEmpty($current)) {
        try {
            $attrs = [System.IO.File]::GetAttributes($current)
            if (($attrs -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
                throw "Refusing reparse point / symbolic link / junction in path: $current"
            }
        } catch [System.IO.FileNotFoundException], [System.IO.DirectoryNotFoundException] {
            # Path segment does not exist yet.
        }
        $parent = [System.IO.Path]::GetDirectoryName($current)
        if ($parent -eq $current) {
            break
        }
        $current = $parent
    }
}

function Resolve-SafeLocalPath {
    param(
        [Parameter(Mandatory = $true)][string]$InputPath,
        [Parameter(Mandatory = $true)][string]$Label
    )
    if ([string]::IsNullOrWhiteSpace($InputPath)) {
        throw "$Label must not be empty."
    }
    $trimmed = $InputPath.Trim()
    if ($trimmed.StartsWith('-') -or $trimmed -match '^[\u2013-\u2015]') {
        throw "$Label must not begin with a dash: $InputPath"
    }
    if ($trimmed -match '^(\\\\|//|\\/|/\\)') {
        throw "$Label must not be a UNC or device path: $InputPath"
    }
    if ($trimmed -match '(?:^|[\\/])\.\.(?:$|[\\/])') {
        throw "$Label must not contain relative '..' traversal segments: $InputPath"
    }
    if ($trimmed -notmatch '^[A-Za-z]:[\\/]') {
        throw "$Label must be a rooted drive-letter path (for example C:\...): $InputPath"
    }

    $segments = ($trimmed.Substring(3)) -split '[\\/]'
    foreach ($seg in $segments) {
        if ($seg -match '^(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\..*)?$') {
            throw "$Label contains a reserved Windows device name: $seg"
        }
    }

    $fullPath = [System.IO.Path]::GetFullPath($trimmed)
    $uri = [System.Uri]::new($fullPath)
    if ($uri.IsUnc -or $fullPath.StartsWith('\\')) {
        throw "$Label resolved to a forbidden UNC path: $fullPath"
    }

    Assert-NoReparsePointChain -FullPath $fullPath
    return $fullPath
}

function Ensure-SafeDirectory {
    param([Parameter(Mandatory = $true)][string]$DirectoryPath)
    Assert-NoReparsePointChain -FullPath $DirectoryPath
    $exists = $true
    $attrs = $null
    try {
        $attrs = [System.IO.File]::GetAttributes($DirectoryPath)
    } catch [System.IO.FileNotFoundException], [System.IO.DirectoryNotFoundException] {
        $exists = $false
    }
    if (-not $exists) {
        [void](New-Item -ItemType Directory -Path $DirectoryPath -Force)
    } elseif (($attrs -band [System.IO.FileAttributes]::Directory) -eq 0) {
        throw "Expected directory path is occupied by a non-directory item: $DirectoryPath"
    }
    Assert-NoReparsePointChain -FullPath $DirectoryPath
}

function Set-RestrictedSidAcl {
    param(
        [Parameter(Mandatory = $true)][string]$TargetPath,
        [Parameter(Mandatory = $true)][bool]$IsDirectory
    )
    $icaclsExe = Join-Path $env:SystemRoot 'System32\icacls.exe'
    if (-not (Test-Path -LiteralPath $icaclsExe -PathType Leaf)) {
        throw "icacls.exe not found at expected path: $icaclsExe"
    }

    $grantSystem = if ($IsDirectory) { '*S-1-5-18:(OI)(CI)F' } else { '*S-1-5-18:F' }
    $grantAdmins = if ($IsDirectory) { '*S-1-5-32-544:(OI)(CI)F' } else { '*S-1-5-32-544:F' }

    # Locale-independent well-known SIDs only:
    # *S-1-5-18 = LocalSystem, *S-1-5-32-544 = Builtin Admins,
    # *S-1-1-0 = World, *S-1-5-11 = Authenticated, *S-1-5-32-545 = Builtin Standard Accounts.
    $icaclsArgs = @(
        $TargetPath,
        '/inheritance:r',
        '/grant:r', $grantSystem,
        '/grant:r', $grantAdmins,
        '/remove:g', '*S-1-1-0',
        '/remove:g', '*S-1-5-11',
        '/remove:g', '*S-1-5-32-545'
    )

    & $icaclsExe @icaclsArgs | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "icacls failed with exit code $LASTEXITCODE for path: $TargetPath"
    }
}

Assert-SafeServiceName -Name $ServiceName

$resolvedPrunsrv = Resolve-SafeLocalPath -InputPath $PrunsrvPath -Label 'PrunsrvPath'
if (-not (Test-Path -LiteralPath $resolvedPrunsrv -PathType Leaf)) {
    throw "prunsrv.exe not found at: $resolvedPrunsrv"
}

$resolvedSourceJar = Resolve-SafeLocalPath -InputPath $JarPath -Label 'JarPath'
if (-not (Test-Path -LiteralPath $resolvedSourceJar -PathType Leaf)) {
    throw "Opermand JAR not found at: $resolvedSourceJar"
}

$resolvedInstallDir = Resolve-SafeLocalPath -InputPath $InstallDir -Label 'InstallDir'
$resolvedDataRoot = Resolve-SafeLocalPath -InputPath $DataRoot -Label 'DataRoot'

$resolvedJavaHome = $null
if (-not [string]::IsNullOrWhiteSpace($JavaHome)) {
    $resolvedJavaHome = Resolve-SafeLocalPath -InputPath $JavaHome -Label 'JavaHome'
    if (-not (Test-Path -LiteralPath $resolvedJavaHome -PathType Container)) {
        throw "JavaHome directory not found at: $resolvedJavaHome"
    }
}

$dataDir = Resolve-SafeLocalPath -InputPath (Join-Path $resolvedDataRoot 'data') -Label 'DataDir'
$configDir = Resolve-SafeLocalPath -InputPath (Join-Path $resolvedDataRoot 'config') -Label 'ConfigDir'
$logDir = Resolve-SafeLocalPath -InputPath (Join-Path $resolvedDataRoot 'logs') -Label 'LogDir'

Ensure-SafeDirectory -DirectoryPath $resolvedInstallDir
Ensure-SafeDirectory -DirectoryPath $resolvedDataRoot
Ensure-SafeDirectory -DirectoryPath $dataDir
Ensure-SafeDirectory -DirectoryPath $configDir
Ensure-SafeDirectory -DirectoryPath $logDir

Set-RestrictedSidAcl -TargetPath $resolvedInstallDir -IsDirectory $true
Set-RestrictedSidAcl -TargetPath $resolvedDataRoot -IsDirectory $true
Set-RestrictedSidAcl -TargetPath $dataDir -IsDirectory $true
Set-RestrictedSidAcl -TargetPath $configDir -IsDirectory $true
Set-RestrictedSidAcl -TargetPath $logDir -IsDirectory $true

$installedJar = Resolve-SafeLocalPath -InputPath (Join-Path $resolvedInstallDir 'opermand.jar') -Label 'InstalledJar'
Copy-Item -LiteralPath $resolvedSourceJar -Destination $installedJar -Force
Set-RestrictedSidAcl -TargetPath $installedJar -IsDirectory $false

$envFile = Resolve-SafeLocalPath -InputPath (Join-Path $configDir 'opermand.env') -Label 'EnvFile'
if (-not (Test-Path -LiteralPath $envFile -PathType Leaf)) {
    $envLines = @(
        '# Opermand Windows service environment reference',
        '# Configure BRIDGE_MCP_TOKEN and BRIDGE_ADMIN_TOKEN securely before starting the service.',
        "BRIDGE_MCP_PORT=$McpPort",
        "BRIDGE_ADMIN_PORT=$AdminPort",
        "BRIDGE_DATA_DIR=$dataDir"
    )
    [System.IO.File]::WriteAllLines($envFile, $envLines, [System.Text.UTF8Encoding]::new($false))
}
Set-RestrictedSidAcl -TargetPath $envFile -IsDirectory $false

$existingService = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
if ($null -ne $existingService) {
    if ($existingService.Status -ne [System.ServiceProcess.ServiceControllerStatus]::Stopped) {
        & $resolvedPrunsrv "//SS//$ServiceName"
        if ($LASTEXITCODE -ne 0) {
            throw "Failed to stop existing service '$ServiceName' (exit code $LASTEXITCODE)."
        }
    }
    & $resolvedPrunsrv "//DS//$ServiceName"
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to remove existing service '$ServiceName' before reinstall (exit code $LASTEXITCODE)."
    }
}

$procrunEnv = "BRIDGE_DATA_DIR=$dataDir#BRIDGE_MCP_PORT=$McpPort#BRIDGE_ADMIN_PORT=$AdminPort"
$prunsrvArgs = @(
    "//IS//$ServiceName",
    '--DisplayName=Opermand MCP Server',
    '--Description=Opermand audited SSH command execution, file transfer, and OS desktop control server',
    '--Startup=auto',
    '--StartMode=jvm',
    '--Jvm=auto',
    "--Classpath=$installedJar",
    '--StartClass=org.springframework.boot.loader.launch.JarLauncher',
    '--StartMethod=main',
    '--StartParams=--opermand.windows-service=true',
    '--StopMode=jvm',
    '--StopClass=java.lang.System',
    '--StopMethod=exit',
    "--StartPath=$dataDir",
    "--LogPath=$logDir",
    '--StdOutput=auto',
    '--StdError=auto',
    '--JvmOptions=--enable-native-access=ALL-UNNAMED',
    "--Environment=$procrunEnv"
)

if ($null -ne $resolvedJavaHome) {
    $prunsrvArgs += "--JavaHome=$resolvedJavaHome"
}

& $resolvedPrunsrv @prunsrvArgs
if ($LASTEXITCODE -ne 0) {
    throw "prunsrv.exe failed to install service '$ServiceName' with exit code $LASTEXITCODE."
}

Write-Output "Installed Windows service '$ServiceName' using JAR '$installedJar' and data root '$resolvedDataRoot'."
