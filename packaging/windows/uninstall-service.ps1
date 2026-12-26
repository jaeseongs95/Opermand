[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$PrunsrvPath,

    [string]$ServiceName = 'Opermand',

    [switch]$PurgeData,

    [string]$DataRoot = $(Join-Path $env:ProgramData 'Opermand')
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Assert-SafeServiceName {
    param([Parameter(Mandatory = $true)][string]$Name)
    if ($Name -notmatch '^[A-Za-z0-9_-]{1,64}$') {
        throw "Invalid ServiceName '$Name'. Only ASCII letters, digits, '_' and '-' (1..64 chars) are allowed."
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

    $current = $fullPath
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

    return $fullPath
}

function Assert-SafePurgeTarget {
    param([Parameter(Mandatory = $true)][string]$FullPath)
    $normalized = $FullPath.TrimEnd('\', '/')
    if ($FullPath -match '^[A-Za-z]:[\\/]?$' -or $normalized -match '^[A-Za-z]:$') {
        throw "Refusing to purge drive root directory: $FullPath"
    }
    $forbidden = @(
        $env:SystemRoot,
        $env:ProgramFiles,
        ${env:ProgramFiles(x86)},
        $env:ProgramData,
        (Join-Path $env:SystemDrive 'Users'),
        $env:USERPROFILE
    ) | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | ForEach-Object { $_.TrimEnd('\', '/') }
    foreach ($root in $forbidden) {
        if ($normalized.Equals($root, [System.StringComparison]::OrdinalIgnoreCase)) {
            throw "Refusing to purge protected system root directory: $FullPath"
        }
    }
}

function Assert-NoNestedReparsePoints {
    param([Parameter(Mandatory = $true)][string]$RootPath)
    $stack = [System.Collections.Generic.Stack[string]]::new()
    $stack.Push($RootPath)
    while ($stack.Count -gt 0) {
        $dir = $stack.Pop()
        $dirAttrs = [System.IO.File]::GetAttributes($dir)
        if (($dirAttrs -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Refusing reparse point / symbolic link / junction in path: $dir"
        }
        foreach ($entry in [System.IO.Directory]::EnumerateFileSystemEntries($dir)) {
            $attrs = [System.IO.File]::GetAttributes($entry)
            if (($attrs -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
                throw "Refusing reparse point / symbolic link / junction in path: $entry"
            }
            if (($attrs -band [System.IO.FileAttributes]::Directory) -ne 0) {
                $stack.Push($entry)
            }
        }
    }
}

Assert-SafeServiceName -Name $ServiceName

$resolvedPrunsrv = Resolve-SafeLocalPath -InputPath $PrunsrvPath -Label 'PrunsrvPath'
if ($PurgeData -or $PSBoundParameters.ContainsKey('DataRoot')) {
    $resolvedDataRoot = Resolve-SafeLocalPath -InputPath $DataRoot -Label 'DataRoot'
}
if (-not (Test-Path -LiteralPath $resolvedPrunsrv -PathType Leaf)) {
    throw "prunsrv.exe not found at: $resolvedPrunsrv"
}

$existingService = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
if ($null -ne $existingService) {
    if ($existingService.Status -ne [System.ServiceProcess.ServiceControllerStatus]::Stopped) {
        & $resolvedPrunsrv "//SS//$ServiceName"
        if ($LASTEXITCODE -ne 0) {
            throw "prunsrv.exe failed to stop service '$ServiceName' with exit code $LASTEXITCODE."
        }
        $existingService.Refresh()
        $existingService.WaitForStatus([System.ServiceProcess.ServiceControllerStatus]::Stopped, [TimeSpan]::FromSeconds(30))
    }

    & $resolvedPrunsrv "//DS//$ServiceName"
    if ($LASTEXITCODE -ne 0) {
        throw "prunsrv.exe failed to delete service '$ServiceName' with exit code $LASTEXITCODE."
    }
    Write-Output "Stopped and removed Windows service '$ServiceName'."
} else {
    Write-Output "Windows service '$ServiceName' is not installed."
}

if ($PurgeData) {
    Assert-SafePurgeTarget -FullPath $resolvedDataRoot
    if (Test-Path -LiteralPath $resolvedDataRoot -PathType Container) {
        Assert-NoNestedReparsePoints -RootPath $resolvedDataRoot
        Remove-Item -LiteralPath $resolvedDataRoot -Recurse -Force
        Write-Output "Purged data directory '$resolvedDataRoot'."
    }
}
