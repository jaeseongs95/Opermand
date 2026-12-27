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

$script:ServiceSidString = 'S-1-5-19'
$script:SystemSidString = 'S-1-5-18'
$script:AdminsSidString = 'S-1-5-32-544'
$script:ServiceUser = 'NT AUTHORITY\LocalService'

if (-not ('Opermand.ServiceFs' -as [type])) {
    Add-Type -Language CSharp -TypeDefinition @'
using System;
using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32.SafeHandles;

namespace Opermand {
    public static class ServiceFs {
        private const uint GENERIC_WRITE = 0x40000000u;
        private const uint READ_CONTROL = 0x00020000u;
        private const uint WRITE_DAC = 0x00040000u;
        private const uint WRITE_OWNER = 0x00080000u;
        private const uint FILE_READ_ATTRIBUTES = 0x00000080u;
        private const uint FILE_SHARE_READ = 0x00000001u;
        private const uint FILE_SHARE_WRITE = 0x00000002u;
        private const uint OPEN_EXISTING = 3u;
        private const uint CREATE_NEW = 1u;
        private const uint FILE_FLAG_BACKUP_SEMANTICS = 0x02000000u;
        private const uint FILE_FLAG_OPEN_REPARSE_POINT = 0x00200000u;
        private const uint FILE_ATTRIBUTE_DIRECTORY = 0x00000010u;
        private const uint FILE_ATTRIBUTE_REPARSE_POINT = 0x00000400u;
        private const uint VOLUME_NAME_DOS = 0x00000000u;
        private const int ERROR_FILE_EXISTS = 80;
        private const int ERROR_ALREADY_EXISTS = 183;
        private const int SE_FILE_OBJECT = 1;
        private const uint OWNER_SECURITY_INFORMATION = 0x00000001u;
        private const uint DACL_SECURITY_INFORMATION = 0x00000004u;
        private const uint PROTECTED_DACL_SECURITY_INFORMATION = 0x80000000u;
        private const uint TOKEN_ADJUST_PRIVILEGES = 0x00000020u;
        private const uint TOKEN_QUERY = 0x00000008u;
        private const uint SE_PRIVILEGE_ENABLED = 0x00000002u;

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
        private static extern IntPtr GetCurrentProcess();

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern uint SetSecurityInfo(
            SafeFileHandle handle,
            int objectType,
            uint securityInfo,
            IntPtr psidOwner,
            IntPtr psidGroup,
            IntPtr pDacl,
            IntPtr pSacl
        );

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

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool WriteFile(
            SafeFileHandle hFile,
            byte[] lpBuffer,
            uint nNumberOfBytesToWrite,
            out uint lpNumberOfBytesWritten,
            IntPtr lpOverlapped
        );

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool FlushFileBuffers(SafeFileHandle hFile);

        private static string NormalizeDosPath(string path) {
            if (path.StartsWith(@"\\?\UNC\", StringComparison.OrdinalIgnoreCase)) {
                throw new InvalidOperationException("Refusing UNC final path: " + path);
            }
            if (path.StartsWith(@"\\?\", StringComparison.Ordinal)) {
                path = path.Substring(4);
            }
            return path.TrimEnd('\\');
        }

        private static void VerifyPinnedHandle(SafeFileHandle handle, string expectedFullPath, bool isDirectory) {
            BY_HANDLE_FILE_INFORMATION info;
            if (!GetFileInformationByHandle(handle, out info)) {
                throw new Win32Exception(Marshal.GetLastWin32Error(), "GetFileInformationByHandle failed for: " + expectedFullPath);
            }
            if ((info.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
                throw new InvalidOperationException("Refusing reparse point / symbolic link / junction in path: " + expectedFullPath);
            }
            bool actualDir = (info.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0;
            if (isDirectory && !actualDir) {
                throw new InvalidOperationException("Expected directory path is occupied by a non-directory item: " + expectedFullPath);
            }
            if (!isDirectory) {
                if (actualDir) {
                    throw new InvalidOperationException("Expected file path is occupied by a directory: " + expectedFullPath);
                }
                if (info.nNumberOfLinks != 1) {
                    throw new InvalidOperationException("Refusing hardlinked file in path: " + expectedFullPath + " (links=" + info.nNumberOfLinks + ")");
                }
            }
            StringBuilder sb = new StringBuilder(512);
            uint len = GetFinalPathNameByHandleW(handle, sb, (uint)sb.Capacity, VOLUME_NAME_DOS);
            if (len == 0) {
                throw new Win32Exception(Marshal.GetLastWin32Error(), "GetFinalPathNameByHandleW failed for: " + expectedFullPath);
            }
            if (len >= sb.Capacity) {
                sb = new StringBuilder((int)len + 2);
                len = GetFinalPathNameByHandleW(handle, sb, (uint)sb.Capacity, VOLUME_NAME_DOS);
                if (len == 0 || len >= sb.Capacity) {
                    throw new Win32Exception(Marshal.GetLastWin32Error(), "GetFinalPathNameByHandleW failed for: " + expectedFullPath);
                }
            }
            string actualFinal = NormalizeDosPath(sb.ToString());
            string expectedNorm = NormalizeDosPath(Path.GetFullPath(expectedFullPath));
            if (!string.Equals(actualFinal, expectedNorm, StringComparison.OrdinalIgnoreCase)) {
                throw new InvalidOperationException("Pinned final path mismatch for '" + expectedNorm + "' (resolved to '" + actualFinal + "').");
            }
        }

        private static SafeFileHandle OpenPinnedHandle(string expectedFullPath, uint desiredAccess, bool isDirectory) {
            // Omit FILE_SHARE_DELETE so the entry cannot be unlinked or replaced with a junction while pinned.
            SafeFileHandle handle = CreateFileW(
                expectedFullPath,
                desiredAccess,
                FILE_SHARE_READ | FILE_SHARE_WRITE,
                IntPtr.Zero,
                OPEN_EXISTING,
                FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
                IntPtr.Zero
            );
            if (handle.IsInvalid) {
                int err = Marshal.GetLastWin32Error();
                handle.Dispose();
                throw new Win32Exception(err, "CreateFileW failed for pinned path: " + expectedFullPath);
            }
            try {
                VerifyPinnedHandle(handle, expectedFullPath, isDirectory);
                return handle;
            } catch {
                handle.Dispose();
                throw;
            }
        }

        public static void AssertPinnedEntry(string expectedFullPath, bool isDirectory) {
            using (OpenPinnedHandle(expectedFullPath, FILE_READ_ATTRIBUTES, isDirectory)) {
            }
        }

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

        private static void ApplySecurityToHandle(SafeFileHandle handle, string expectedFullPath, byte[] daclBinary, byte[] ownerSidBinary) {
            bool setOwner = ownerSidBinary != null && ownerSidBinary.Length > 0;
            uint secInfo = DACL_SECURITY_INFORMATION | PROTECTED_DACL_SECURITY_INFORMATION | (setOwner ? OWNER_SECURITY_INFORMATION : 0u);
            IntPtr daclPtr = Marshal.AllocHGlobal(daclBinary.Length);
            IntPtr ownerPtr = IntPtr.Zero;
            try {
                Marshal.Copy(daclBinary, 0, daclPtr, daclBinary.Length);
                if (setOwner) {
                    ownerPtr = Marshal.AllocHGlobal(ownerSidBinary.Length);
                    Marshal.Copy(ownerSidBinary, 0, ownerPtr, ownerSidBinary.Length);
                }
                uint result = SetSecurityInfo(handle, SE_FILE_OBJECT, secInfo, ownerPtr, IntPtr.Zero, daclPtr, IntPtr.Zero);
                if (result != 0) {
                    throw new Win32Exception((int)result, "SetSecurityInfo failed for pinned path: " + expectedFullPath);
                }
            } finally {
                Marshal.FreeHGlobal(daclPtr);
                if (ownerPtr != IntPtr.Zero) {
                    Marshal.FreeHGlobal(ownerPtr);
                }
            }
        }

        public static void ApplyPinnedSecurity(string expectedFullPath, bool isDirectory, byte[] daclBinary, byte[] ownerSidBinary) {
            if (daclBinary == null || daclBinary.Length == 0) {
                throw new ArgumentException("daclBinary must not be empty.", "daclBinary");
            }
            bool setOwner = ownerSidBinary != null && ownerSidBinary.Length > 0;
            TryEnablePrivilege("SeBackupPrivilege");
            if (setOwner) {
                TryEnablePrivilege("SeTakeOwnershipPrivilege");
                TryEnablePrivilege("SeRestorePrivilege");
            }
            uint access = READ_CONTROL | WRITE_DAC | (setOwner ? WRITE_OWNER : 0u);
            using (SafeFileHandle handle = OpenPinnedHandle(expectedFullPath, access, isDirectory)) {
                ApplySecurityToHandle(handle, expectedFullPath, daclBinary, ownerSidBinary);
            }
        }

        public static bool CreateEnvFileIfAbsent(string expectedFullPath, byte[] utf8Bytes, byte[] daclBinary, byte[] ownerSidBinary) {
            if (daclBinary == null || daclBinary.Length == 0) {
                throw new ArgumentException("daclBinary must not be empty.", "daclBinary");
            }
            bool setOwner = ownerSidBinary != null && ownerSidBinary.Length > 0;
            TryEnablePrivilege("SeBackupPrivilege");
            if (setOwner) {
                TryEnablePrivilege("SeTakeOwnershipPrivilege");
                TryEnablePrivilege("SeRestorePrivilege");
            }
            SafeFileHandle handle = CreateFileW(
                expectedFullPath,
                GENERIC_WRITE | READ_CONTROL | WRITE_DAC | (setOwner ? WRITE_OWNER : 0u),
                0u,
                IntPtr.Zero,
                CREATE_NEW,
                FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
                IntPtr.Zero
            );
            if (handle.IsInvalid) {
                int err = Marshal.GetLastWin32Error();
                handle.Dispose();
                if (err == ERROR_FILE_EXISTS || err == ERROR_ALREADY_EXISTS) {
                    return false;
                }
                throw new Win32Exception(err, "CreateFileW(CREATE_NEW) failed for: " + expectedFullPath);
            }
            using (handle) {
                VerifyPinnedHandle(handle, expectedFullPath, false);
                if (utf8Bytes != null && utf8Bytes.Length > 0) {
                    int offset = 0;
                    while (offset < utf8Bytes.Length) {
                        int remaining = utf8Bytes.Length - offset;
                        byte[] chunk = offset == 0 ? utf8Bytes : new byte[remaining];
                        if (offset > 0) {
                            Buffer.BlockCopy(utf8Bytes, offset, chunk, 0, remaining);
                        }
                        uint written;
                        if (!WriteFile(handle, chunk, (uint)chunk.Length, out written, IntPtr.Zero) || written == 0) {
                            throw new Win32Exception(Marshal.GetLastWin32Error(), "WriteFile failed for: " + expectedFullPath);
                        }
                        offset += (int)written;
                    }
                    if (!FlushFileBuffers(handle)) {
                        throw new Win32Exception(Marshal.GetLastWin32Error(), "FlushFileBuffers failed for: " + expectedFullPath);
                    }
                }
                ApplySecurityToHandle(handle, expectedFullPath, daclBinary, ownerSidBinary);
                return true;
            }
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
    [Opermand.ServiceFs]::AssertPinnedEntry($DirectoryPath, $true)
}

function New-ProtectedDaclBinary {
    param(
        [Parameter(Mandatory = $true)][bool]$IsDirectory,
        [Parameter(Mandatory = $true)][hashtable[]]$Grants
    )
    $dacl = [System.Security.AccessControl.DiscretionaryAcl]::new($IsDirectory, $false, $Grants.Count)
    $inhFlags = if ($IsDirectory) {
        [System.Security.AccessControl.InheritanceFlags]::ContainerInherit -bor [System.Security.AccessControl.InheritanceFlags]::ObjectInherit
    } else {
        [System.Security.AccessControl.InheritanceFlags]::None
    }
    $propFlags = [System.Security.AccessControl.PropagationFlags]::None
    foreach ($entry in $Grants) {
        $sid = [System.Security.Principal.SecurityIdentifier]::new($entry.Sid)
        $mask = [int]$entry.Rights
        $dacl.AddAccess([System.Security.AccessControl.AccessControlType]::Allow, $sid, $mask, $inhFlags, $propFlags)
    }
    $bytes = [byte[]]::new($dacl.BinaryLength)
    $dacl.GetBinaryForm($bytes, 0)
    return $bytes
}

function Resolve-ServiceRights {
    param([Parameter(Mandatory = $true)][string]$ServiceAccess)
    switch ($ServiceAccess) {
        'F' { return [System.Security.AccessControl.FileSystemRights]::FullControl }
        'M' { return [System.Security.AccessControl.FileSystemRights]::Modify }
        'RX' { return [System.Security.AccessControl.FileSystemRights]::ReadAndExecute }
        default { throw "Unsupported ServiceAccess token: $ServiceAccess" }
    }
}

function Set-RestrictedSidAcl {
    param(
        [Parameter(Mandatory = $true)][string]$TargetPath,
        [Parameter(Mandatory = $true)][bool]$IsDirectory,
        [string]$ServiceAccess = 'M'
    )
    # Locale-independent well-known SIDs only:
    # S-1-5-18 (LocalSystem), S-1-5-32-544 (Builtin Admins), S-1-5-19 (LocalService).
    # Protected DACL omits inheritance and grants no access to broader built-in groups.
    $grants = @(
        @{ Sid = $script:SystemSidString; Rights = [System.Security.AccessControl.FileSystemRights]::FullControl },
        @{ Sid = $script:AdminsSidString; Rights = [System.Security.AccessControl.FileSystemRights]::FullControl },
        @{ Sid = $script:ServiceSidString; Rights = (Resolve-ServiceRights -ServiceAccess $ServiceAccess) }
    )
    $daclBinary = New-ProtectedDaclBinary -IsDirectory $IsDirectory -Grants $grants
    [Opermand.ServiceFs]::ApplyPinnedSecurity($TargetPath, $IsDirectory, $daclBinary, $null)
}

function Get-ServiceOwnerOnlySecurity {
    $ownerSid = [System.Security.Principal.SecurityIdentifier]::new($script:ServiceSidString)
    $ownerBytes = [byte[]]::new($ownerSid.BinaryLength)
    $ownerSid.GetBinaryForm($ownerBytes, 0)
    $grants = @(
        @{ Sid = $script:ServiceSidString; Rights = [System.Security.AccessControl.FileSystemRights]::FullControl }
    )
    $daclBinary = New-ProtectedDaclBinary -IsDirectory $false -Grants $grants
    return @{ Dacl = $daclBinary; Owner = $ownerBytes }
}

function Set-ServiceOwnerOnlyAcl {
    param([Parameter(Mandatory = $true)][string]$TargetPath)
    $sec = Get-ServiceOwnerOnlySecurity
    [Opermand.ServiceFs]::ApplyPinnedSecurity($TargetPath, $false, $sec.Dacl, $sec.Owner)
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
# while LocalSystem (S-1-5-18) and Builtin Admins (S-1-5-32-544) retain Full Control.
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

    $envLines = @(
        '# Opermand Windows service environment reference',
        '# Configure BRIDGE_MCP_TOKEN and BRIDGE_ADMIN_TOKEN securely before starting the service.',
        "BRIDGE_MCP_PORT=$McpPort",
        "BRIDGE_ADMIN_PORT=$AdminPort",
        "BRIDGE_DATA_DIR=$dataDir"
    )
    $envBytes = [System.Text.Encoding]::UTF8.GetBytes(($envLines -join "`r`n") + "`r`n")
    $envSec = Get-ServiceOwnerOnlySecurity
    $envCreated = [Opermand.ServiceFs]::CreateEnvFileIfAbsent($envFile, $envBytes, $envSec.Dacl, $envSec.Owner)
    if (-not $envCreated) {
        Set-ServiceOwnerOnlyAcl -TargetPath $envFile
    }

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
