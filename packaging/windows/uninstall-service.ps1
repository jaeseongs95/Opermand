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

if (-not ('Opermand.ServicePurgeFs' -as [type])) {
    Add-Type -Language CSharp -TypeDefinition @'
using System;
using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32.SafeHandles;

namespace Opermand {
    public static class ServicePurgeFs {
        private const uint DELETE = 0x00010000u;
        private const uint SYNCHRONIZE = 0x00100000u;
        private const uint FILE_READ_ATTRIBUTES = 0x00000080u;
        private const uint FILE_WRITE_ATTRIBUTES = 0x00000100u;
        private const uint FILE_SHARE_READ = 0x00000001u;
        private const uint FILE_SHARE_WRITE = 0x00000002u;
        private const uint OPEN_EXISTING = 3u;
        private const uint FILE_FLAG_BACKUP_SEMANTICS = 0x02000000u;
        private const uint FILE_FLAG_OPEN_REPARSE_POINT = 0x00200000u;
        private const uint FILE_ATTRIBUTE_READONLY = 0x00000001u;
        private const uint FILE_ATTRIBUTE_DIRECTORY = 0x00000010u;
        private const uint FILE_ATTRIBUTE_REPARSE_POINT = 0x00000400u;
        private const uint VOLUME_NAME_DOS = 0x00000000u;
        private const int FileBasicInfo = 0;
        private const int FileDispositionInfo = 4;
        private const uint TOKEN_ADJUST_PRIVILEGES = 0x00000020u;
        private const uint TOKEN_QUERY = 0x00000008u;
        private const uint SE_PRIVILEGE_ENABLED = 0x00000002u;

        [StructLayout(LayoutKind.Sequential)]
        private struct LUID {
            public uint LowPart;
            public int HighPart;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct LUID_AND_ATTRIBUTES {
            public LUID Luid;
            public uint Attributes;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct TOKEN_PRIVILEGES {
            public uint PrivilegeCount;
            public LUID_AND_ATTRIBUTES Privileges;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct FILETIME {
            public uint dwLowDateTime;
            public uint dwHighDateTime;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct BY_HANDLE_FILE_INFORMATION {
            public uint dwFileAttributes;
            public FILETIME ftCreationTime;
            public FILETIME ftLastAccessTime;
            public FILETIME ftLastWriteTime;
            public uint dwVolumeSerialNumber;
            public uint nFileSizeHigh;
            public uint nFileSizeLow;
            public uint nNumberOfLinks;
            public uint nFileIndexHigh;
            public uint nFileIndexLow;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct FILE_BASIC_INFO {
            public long CreationTime;
            public long LastAccessTime;
            public long LastWriteTime;
            public long ChangeTime;
            public uint FileAttributes;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct FILE_DISPOSITION_INFO {
            [MarshalAs(UnmanagedType.U1)]
            public bool DeleteFile;
        }

        [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        private static extern SafeFileHandle CreateFileW(
            string lpFileName,
            uint dwDesiredAccess,
            uint dwShareMode,
            IntPtr lpSecurityAttributes,
            uint dwCreationDisposition,
            uint dwFlagsAndAttributes,
            IntPtr hTemplateFile
        );

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool GetFileInformationByHandle(
            SafeFileHandle hFile,
            out BY_HANDLE_FILE_INFORMATION lpFileInformation
        );

        [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        private static extern uint GetFinalPathNameByHandleW(
            SafeFileHandle hFile,
            StringBuilder lpszFilePath,
            uint cchFilePath,
            uint dwFlags
        );

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool SetFileInformationByHandle(
            SafeFileHandle hFile,
            int fileInformationClass,
            IntPtr fileInformation,
            uint bufferSize
        );

        [DllImport("kernel32.dll")]
        private static extern IntPtr GetCurrentProcess();

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern bool OpenProcessToken(
            IntPtr processHandle,
            uint desiredAccess,
            out IntPtr tokenHandle
        );

        [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        private static extern bool LookupPrivilegeValueW(
            string lpSystemName,
            string lpName,
            out LUID lpLuid
        );

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern bool AdjustTokenPrivileges(
            IntPtr tokenHandle,
            bool disableAllPrivileges,
            ref TOKEN_PRIVILEGES newState,
            uint bufferLength,
            IntPtr previousState,
            IntPtr returnLength
        );

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool CloseHandle(IntPtr hObject);

        private static void TryEnablePrivilege(string privilegeName) {
            IntPtr token;
            if (!OpenProcessToken(GetCurrentProcess(), TOKEN_ADJUST_PRIVILEGES | TOKEN_QUERY, out token)) {
                return;
            }
            try {
                LUID luid;
                if (!LookupPrivilegeValueW(null, privilegeName, out luid)) {
                    return;
                }
                TOKEN_PRIVILEGES tp = new TOKEN_PRIVILEGES();
                tp.PrivilegeCount = 1;
                tp.Privileges.Luid = luid;
                tp.Privileges.Attributes = SE_PRIVILEGE_ENABLED;
                AdjustTokenPrivileges(token, false, ref tp, 0, IntPtr.Zero, IntPtr.Zero);
            } finally {
                CloseHandle(token);
            }
        }

        private static string NormalizeDosPath(string path) {
            if (path.StartsWith(@"\\?\UNC\", StringComparison.OrdinalIgnoreCase)) {
                throw new InvalidOperationException("Refusing UNC final path: " + path);
            }
            if (path.StartsWith(@"\\?\", StringComparison.Ordinal)) {
                path = path.Substring(4);
            }
            return path.TrimEnd('\\');
        }

        private static string ReadFinalDosPath(SafeFileHandle handle, string label) {
            StringBuilder sb = new StringBuilder(512);
            uint len = GetFinalPathNameByHandleW(handle, sb, (uint)sb.Capacity, VOLUME_NAME_DOS);
            if (len == 0) {
                throw new Win32Exception(Marshal.GetLastWin32Error(), "GetFinalPathNameByHandleW failed for: " + label);
            }
            if (len >= sb.Capacity) {
                sb = new StringBuilder((int)len + 2);
                len = GetFinalPathNameByHandleW(handle, sb, (uint)sb.Capacity, VOLUME_NAME_DOS);
                if (len == 0 || len >= sb.Capacity) {
                    throw new Win32Exception(Marshal.GetLastWin32Error(), "GetFinalPathNameByHandleW failed for: " + label);
                }
            }
            return NormalizeDosPath(sb.ToString());
        }

        private static void ClearReadOnlyIfNeeded(SafeFileHandle handle, uint attrs, string path) {
            if ((attrs & FILE_ATTRIBUTE_READONLY) == 0) {
                return;
            }
            uint updated = attrs & ~FILE_ATTRIBUTE_READONLY;
            if (updated == 0) {
                updated = 0x00000080u;
            }
            FILE_BASIC_INFO basic = new FILE_BASIC_INFO();
            basic.FileAttributes = updated;
            int size = Marshal.SizeOf(typeof(FILE_BASIC_INFO));
            IntPtr ptr = Marshal.AllocHGlobal(size);
            try {
                Marshal.StructureToPtr(basic, ptr, false);
                if (!SetFileInformationByHandle(handle, FileBasicInfo, ptr, (uint)size)) {
                    throw new Win32Exception(Marshal.GetLastWin32Error(), "SetFileInformationByHandle(FileBasicInfo) failed for: " + path);
                }
            } finally {
                Marshal.FreeHGlobal(ptr);
            }
        }

        private static void MarkDeleteOnClose(SafeFileHandle handle, string path) {
            FILE_DISPOSITION_INFO disp = new FILE_DISPOSITION_INFO();
            disp.DeleteFile = true;
            int size = Marshal.SizeOf(typeof(FILE_DISPOSITION_INFO));
            IntPtr ptr = Marshal.AllocHGlobal(size);
            try {
                Marshal.StructureToPtr(disp, ptr, false);
                if (!SetFileInformationByHandle(handle, FileDispositionInfo, ptr, (uint)size)) {
                    throw new Win32Exception(Marshal.GetLastWin32Error(), "SetFileInformationByHandle(FileDispositionInfo) failed for: " + path);
                }
            } finally {
                Marshal.FreeHGlobal(ptr);
            }
        }

        private static bool IsWithinRoot(string candidate, string rootNorm) {
            if (string.Equals(candidate, rootNorm, StringComparison.OrdinalIgnoreCase)) {
                return true;
            }
            return candidate.StartsWith(rootNorm + "\\", StringComparison.OrdinalIgnoreCase);
        }

        private static void RemoveEntryPinned(string entryPath, string rootNorm, bool requireDirectory) {
            // Omit FILE_SHARE_DELETE so entries cannot be replaced with junctions between verification and deletion.
            SafeFileHandle handle = CreateFileW(
                entryPath,
                DELETE | FILE_READ_ATTRIBUTES | FILE_WRITE_ATTRIBUTES | SYNCHRONIZE,
                FILE_SHARE_READ | FILE_SHARE_WRITE,
                IntPtr.Zero,
                OPEN_EXISTING,
                FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
                IntPtr.Zero
            );
            if (handle.IsInvalid) {
                int err = Marshal.GetLastWin32Error();
                handle.Dispose();
                throw new Win32Exception(err, "CreateFileW failed for purge path: " + entryPath);
            }
            using (handle) {
                BY_HANDLE_FILE_INFORMATION info;
                if (!GetFileInformationByHandle(handle, out info)) {
                    throw new Win32Exception(Marshal.GetLastWin32Error(), "GetFileInformationByHandle failed for: " + entryPath);
                }
                if ((info.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
                    throw new InvalidOperationException("Refusing reparse point / symbolic link / junction in path: " + entryPath);
                }
                string finalPath = ReadFinalDosPath(handle, entryPath);
                string expectedNorm = NormalizeDosPath(Path.GetFullPath(entryPath));
                if (!string.Equals(finalPath, expectedNorm, StringComparison.OrdinalIgnoreCase) || !IsWithinRoot(finalPath, rootNorm)) {
                    throw new InvalidOperationException("Pinned purge path mismatch or escaped root: " + finalPath);
                }
                bool isDir = (info.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0;
                if (requireDirectory && !isDir) {
                    throw new InvalidOperationException("Expected directory for purge root: " + entryPath);
                }
                if (isDir) {
                    foreach (string child in Directory.EnumerateFileSystemEntries(finalPath)) {
                        RemoveEntryPinned(child, rootNorm, false);
                    }
                }
                ClearReadOnlyIfNeeded(handle, info.dwFileAttributes, finalPath);
                MarkDeleteOnClose(handle, finalPath);
            }
        }

        public static void RemovePinnedTree(string rootPath) {
            TryEnablePrivilege("SeBackupPrivilege");
            TryEnablePrivilege("SeRestorePrivilege");
            string rootNorm = NormalizeDosPath(Path.GetFullPath(rootPath));
            RemoveEntryPinned(rootNorm, rootNorm, true);
        }
    }
}
'@
}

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

function Remove-SafeDirectoryTree {
    param([Parameter(Mandatory = $true)][string]$RootPath)
    Assert-NoNestedReparsePoints -RootPath $RootPath
    [Opermand.ServicePurgeFs]::RemovePinnedTree($RootPath)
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
        Remove-SafeDirectoryTree -RootPath $resolvedDataRoot
        Write-Output "Purged data directory '$resolvedDataRoot'."
    }
}
