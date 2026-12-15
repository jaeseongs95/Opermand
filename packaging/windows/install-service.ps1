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
    [int]$AdminPort = 39125,

    [string]$ExpectedJarSha256 = ''
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$script:ServiceSid = '*S-1-5-19'
$script:ServiceUser = 'NT AUTHORITY\LocalService'

function Assert-SafeServiceName {
    param([Parameter(Mandatory = $true)][string]$Name)
    if ($Name -notmatch '^[A-Za-z0-9_-]{1,64}$') {
        throw "Invalid ServiceName '$Name'. Only ASCII letters, digits, '_' and '-' (1..64 chars) are allowed."
    }
}

function Assert-NotRootPath {
    param(
        [Parameter(Mandatory = $true)][string]$FullPath,
        [Parameter(Mandatory = $true)][string]$Label
    )
    if ($FullPath -match '^[A-Za-z]:[\\/]?$') {
        throw "$Label must not be a drive root path: $FullPath"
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
    if ($InputPath -match '[#;\x00-\x1F\x7F]') {
        throw "$Label must not contain '#', ';', or control characters: $InputPath"
    }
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

    $remainder = $trimmed.Substring(3)
    if ($remainder.Contains(':')) {
        throw "$Label must not contain ':' (NTFS alternate data stream): $InputPath"
    }
    $segments = $remainder -split '[\\/]'
    foreach ($seg in $segments) {
        $normalizedSeg = $seg.TrimEnd(' ', '.')
        if ($normalizedSeg -match '^(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])[ ]*(?:\..*)?$') {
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

function Clear-AllExplicitAndInheritedAce {
    param(
        [Parameter(Mandatory = $true)][string]$TargetPath,
        [Parameter(Mandatory = $true)][bool]$IsDirectory
    )
    $sections = [System.Security.AccessControl.AccessControlSections]::Access
    if ($IsDirectory) {
        $dirInfo = [System.IO.DirectoryInfo]::new($TargetPath)
        $acl = $dirInfo.GetAccessControl($sections)
        $acl.SetAccessRuleProtection($true, $false)
        foreach ($rule in @($acl.GetAccessRules($true, $true, [System.Security.Principal.SecurityIdentifier]))) {
            [void]$acl.RemoveAccessRuleSpecific($rule)
        }
        $dirInfo.SetAccessControl($acl)
    } else {
        $fileInfo = [System.IO.FileInfo]::new($TargetPath)
        $acl = $fileInfo.GetAccessControl($sections)
        $acl.SetAccessRuleProtection($true, $false)
        foreach ($rule in @($acl.GetAccessRules($true, $true, [System.Security.Principal.SecurityIdentifier]))) {
            [void]$acl.RemoveAccessRuleSpecific($rule)
        }
        $fileInfo.SetAccessControl($acl)
    }
}

function Set-RestrictedSidAcl {
    param(
        [Parameter(Mandatory = $true)][string]$TargetPath,
        [Parameter(Mandatory = $true)][bool]$IsDirectory,
        [string]$ServiceAccess = 'M'
    )
    $icaclsExe = Join-Path $env:SystemRoot 'System32\icacls.exe'
    if (-not (Test-Path -LiteralPath $icaclsExe -PathType Leaf)) {
        throw "icacls.exe not found at expected path: $icaclsExe"
    }

    Clear-AllExplicitAndInheritedAce -TargetPath $TargetPath -IsDirectory $IsDirectory

    $grantSystem = if ($IsDirectory) { '*S-1-5-18:(OI)(CI)F' } else { '*S-1-5-18:F' }
    $grantAdmins = if ($IsDirectory) { '*S-1-5-32-544:(OI)(CI)F' } else { '*S-1-5-32-544:F' }
    $grantService = if ($IsDirectory) { "$($script:ServiceSid):(OI)(CI)$ServiceAccess" } else { "$($script:ServiceSid):$ServiceAccess" }

    # Locale-independent well-known SIDs only:
    # *S-1-5-18 = LocalSystem, *S-1-5-32-544 = Builtin Admins, *S-1-5-19 = LocalService,
    # *S-1-1-0 = World, *S-1-5-11 = Authenticated, *S-1-5-32-545 = Builtin Standard Accounts.
    $icaclsArgs = @(
        $TargetPath,
        '/inheritance:r',
        '/grant:r', $grantSystem,
        '/grant:r', $grantAdmins,
        '/grant:r', $grantService,
        '/remove:g', '*S-1-1-0',
        '/remove:g', '*S-1-5-11',
        '/remove:g', '*S-1-5-32-545'
    )

    & $icaclsExe @icaclsArgs | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "icacls failed with exit code $LASTEXITCODE for path: $TargetPath"
    }
}

function Set-ServiceOwnerOnlyAcl {
    param([Parameter(Mandatory = $true)][string]$TargetPath)
    $icaclsExe = Join-Path $env:SystemRoot 'System32\icacls.exe'
    if (-not (Test-Path -LiteralPath $icaclsExe -PathType Leaf)) {
        throw "icacls.exe not found at expected path: $icaclsExe"
    }
    $takeownExe = Join-Path $env:SystemRoot 'System32\takeown.exe'
    if (-not (Test-Path -LiteralPath $takeownExe -PathType Leaf)) {
        throw "takeown.exe not found at expected path: $takeownExe"
    }
    # Reclaim temporary ownership to Builtin Admins (*S-1-5-32-544) so repeated upgrades remain
    # idempotent when the file is already owned exclusively by the service account.
    & $takeownExe '/F' $TargetPath '/A' | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "takeown failed with exit code $LASTEXITCODE for path: $TargetPath"
    }
    & $icaclsExe $TargetPath '/grant:r' '*S-1-5-32-544:F' | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "icacls temporary admin grant failed with exit code $LASTEXITCODE for path: $TargetPath"
    }
    Clear-AllExplicitAndInheritedAce -TargetPath $TargetPath -IsDirectory $false
    $icaclsArgs = @(
        $TargetPath,
        '/inheritance:r',
        '/grant:r', "$($script:ServiceSid):F",
        '/remove:g', '*S-1-1-0',
        '/remove:g', '*S-1-5-11',
        '/remove:g', '*S-1-5-32-545'
    )
    & $icaclsExe @icaclsArgs | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "icacls grant failed with exit code $LASTEXITCODE for path: $TargetPath"
    }
    & $icaclsExe $TargetPath '/setowner' $script:ServiceSid | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "icacls /setowner failed with exit code $LASTEXITCODE for path: $TargetPath"
    }
}

function Get-FileSha256Hex {
    param([Parameter(Mandatory = $true)][string]$FilePath)
    $sha256 = [System.Security.Cryptography.SHA256]::Create()
    $stream = [System.IO.File]::OpenRead($FilePath)
    try {
        $hashBytes = $sha256.ComputeHash($stream)
        return ([System.BitConverter]::ToString($hashBytes) -replace '-', '').ToLowerInvariant()
    } finally {
        $stream.Dispose()
        $sha256.Dispose()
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
Assert-NotRootPath -FullPath $resolvedInstallDir -Label 'InstallDir'
Assert-NotRootPath -FullPath $resolvedDataRoot -Label 'DataRoot'

if (-not [string]::IsNullOrWhiteSpace($ExpectedJarSha256)) {
    if ($ExpectedJarSha256.Trim() -notmatch '^[A-Fa-f0-9]{64}$') {
        throw "ExpectedJarSha256 must be a 64-character hexadecimal SHA-256 digest."
    }
    $preflightSha = Get-FileSha256Hex -FilePath $resolvedSourceJar
    if ($preflightSha -ine $ExpectedJarSha256.Trim()) {
        throw "SHA-256 verification failed for '$resolvedSourceJar' (expected $($ExpectedJarSha256.Trim().ToLowerInvariant()), got $preflightSha)."
    }
}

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

Set-RestrictedSidAcl -TargetPath $resolvedInstallDir -IsDirectory $true -ServiceAccess 'RX'
Set-RestrictedSidAcl -TargetPath $resolvedDataRoot -IsDirectory $true -ServiceAccess 'M'
Set-RestrictedSidAcl -TargetPath $dataDir -IsDirectory $true -ServiceAccess 'M'
# Grant Modify (M) on configDir so EnvironmentFileEditor can write atomic temp files and env-backups
# while LocalSystem (*S-1-5-18) and Builtin Admins (*S-1-5-32-544) retain Full Control.
Set-RestrictedSidAcl -TargetPath $configDir -IsDirectory $true -ServiceAccess 'M'
Set-RestrictedSidAcl -TargetPath $logDir -IsDirectory $true -ServiceAccess 'M'

$stageJar = Resolve-SafeLocalPath -InputPath (Join-Path $resolvedInstallDir 'opermand.jar.stage') -Label 'StageJar'
$installedJar = Resolve-SafeLocalPath -InputPath (Join-Path $resolvedInstallDir 'opermand.jar') -Label 'InstalledJar'
$backupJar = Resolve-SafeLocalPath -InputPath (Join-Path $resolvedInstallDir 'opermand.jar.bak') -Label 'BackupJar'
Copy-Item -LiteralPath $resolvedSourceJar -Destination $stageJar -Force
if (-not [string]::IsNullOrWhiteSpace($ExpectedJarSha256)) {
    $actualSha = Get-FileSha256Hex -FilePath $stageJar
    if ($actualSha -ine $ExpectedJarSha256.Trim()) {
        Remove-Item -LiteralPath $stageJar -Force -ErrorAction SilentlyContinue
        throw "SHA-256 verification failed for '$resolvedSourceJar' (expected $($ExpectedJarSha256.Trim().ToLowerInvariant()), got $actualSha)."
    }
}

# Stop an existing running service before replacing opermand.jar so Windows JVM file locks cannot
# cause a sharing violation during in-place upgrades.
$existingService = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
$serviceVerb = "//IS//$ServiceName"
$wasRunning = $false
if ($null -ne $existingService) {
    if ($existingService.Status -ne [System.ServiceProcess.ServiceControllerStatus]::Stopped) {
        $wasRunning = ($existingService.Status -eq [System.ServiceProcess.ServiceControllerStatus]::Running)
        & $resolvedPrunsrv "//SS//$ServiceName"
        if ($LASTEXITCODE -ne 0) {
            Remove-Item -LiteralPath $stageJar -Force -ErrorAction SilentlyContinue
            throw "Failed to stop existing service '$ServiceName' (exit code $LASTEXITCODE)."
        }
        $existingService.WaitForStatus(
            [System.ServiceProcess.ServiceControllerStatus]::Stopped,
            [System.TimeSpan]::FromSeconds(30)
        )
    }
    $serviceVerb = "//US//$ServiceName"
}

$envFile = Resolve-SafeLocalPath -InputPath (Join-Path $configDir 'opermand.env') -Label 'EnvFile'
$prunsrvArgs = @(
    $serviceVerb,
    '--DisplayName=Opermand MCP Server',
    '--Description=Opermand audited SSH command execution, file transfer, and OS desktop control server',
    "--ServiceUser=$($script:ServiceUser)",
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
    '--StopParams=0',
    "--StartPath=$dataDir",
    "--LogPath=$logDir",
    '--StdOutput=auto',
    '--StdError=auto',
    '--JvmOptions=--enable-native-access=ALL-UNNAMED',
    "++JvmOptions=-Dopermand.secret-env-file=$envFile",
    "++JvmOptions=-Dopermand.env.file=$envFile",
    "--Environment=BRIDGE_DATA_DIR=$dataDir"
)

if ($null -ne $resolvedJavaHome) {
    $prunsrvArgs += "--JavaHome=$resolvedJavaHome"
}

$jarBackedUp = $false
try {
    if (Test-Path -LiteralPath $backupJar -PathType Leaf) {
        Remove-Item -LiteralPath $backupJar -Force
    }
    if (Test-Path -LiteralPath $installedJar -PathType Leaf) {
        Move-Item -LiteralPath $installedJar -Destination $backupJar -Force
        $jarBackedUp = $true
    }
    Move-Item -LiteralPath $stageJar -Destination $installedJar -Force
    Set-RestrictedSidAcl -TargetPath $installedJar -IsDirectory $false -ServiceAccess 'RX'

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
    Set-ServiceOwnerOnlyAcl -TargetPath $envFile

    & $resolvedPrunsrv @prunsrvArgs
    if ($LASTEXITCODE -ne 0) {
        throw "prunsrv.exe failed to install service '$ServiceName' with exit code $LASTEXITCODE."
    }

    if ($wasRunning) {
        & $resolvedPrunsrv "//ES//$ServiceName"
        if ($LASTEXITCODE -ne 0) {
            throw "prunsrv.exe failed to restart service '$ServiceName' with exit code $LASTEXITCODE."
        }
    }

    if ($jarBackedUp -and (Test-Path -LiteralPath $backupJar -PathType Leaf)) {
        Remove-Item -LiteralPath $backupJar -Force -ErrorAction SilentlyContinue
    }
} catch {
    if (Test-Path -LiteralPath $stageJar -PathType Leaf) {
        Remove-Item -LiteralPath $stageJar -Force -ErrorAction SilentlyContinue
    }
    if ($jarBackedUp -and (Test-Path -LiteralPath $backupJar -PathType Leaf)) {
        try {
            Move-Item -LiteralPath $backupJar -Destination $installedJar -Force
            Set-RestrictedSidAcl -TargetPath $installedJar -IsDirectory $false -ServiceAccess 'RX'
        } catch {
            Write-Warning "Failed to restore previous JAR backup '$backupJar': $_"
        }
    }
    throw
}

Write-Output "Installed Windows service '$ServiceName' using JAR '$installedJar' and data root '$resolvedDataRoot'."
