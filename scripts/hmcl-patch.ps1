#!/usr/bin/env pwsh
<#
.SYNOPSIS
    Applies, verifies, or reverses Chiffon Launcher's patches against third_party/HMCL.
.DESCRIPTION
    Supports:
      -Check / --check       Verify third_party/HMCL is at the pinned commit and all patches are applied cleanly.
      -Apply / --apply       Apply patches idempotently (runs `git apply --check` before applying). Default mode.
      -Reverse / --reverse   Reverse applied patches to restore a clean submodule working tree.
#>
[CmdletBinding()]
param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$CliArgs
)

$ErrorActionPreference = 'Stop'

$PinnedCommit = '95fefc26d3038ed7e90b73b4f8def42c3c10a352'
$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$SubmoduleDir = Join-Path $RepoRoot 'third_party\HMCL'
$PatchDir = Join-Path $RepoRoot 'patches\hmcl'

$Mode = 'apply'
foreach ($arg in $CliArgs) {
    switch ($arg.ToLowerInvariant()) {
        '--check'   { $Mode = 'check' }
        '-check'    { $Mode = 'check' }
        '--apply'   { $Mode = 'apply' }
        '-apply'    { $Mode = 'apply' }
        '--reverse' { $Mode = 'reverse' }
        '-reverse'  { $Mode = 'reverse' }
        default {
            Write-Error "Unknown argument: $arg. Expected one of: --apply, --check, --reverse"
            exit 2
        }
    }
}

if (-not (Test-Path (Join-Path $SubmoduleDir '.git'))) {
    Write-Error "HMCL submodule not initialized at $SubmoduleDir. Run: git submodule update --init third_party/HMCL"
    exit 1
}

$CurrentCommit = (git -C $SubmoduleDir rev-parse HEAD).Trim()
if ($CurrentCommit -ne $PinnedCommit) {
    Write-Error "HMCL submodule HEAD mismatch. Expected $PinnedCommit, found $CurrentCommit"
    exit 1
}

$Patches = Get-ChildItem -Path $PatchDir -Filter '*.patch' | Sort-Object Name
if ($Patches.Count -eq 0) {
    Write-Error "No patch files found in $PatchDir"
    exit 1
}

function Test-GitApply {
    param([string[]]$GitArgs)
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & git -C $SubmoduleDir apply @GitArgs 2>$null
        return ($LASTEXITCODE -eq 0)
    } finally {
        $ErrorActionPreference = $prevPref
    }
}

switch ($Mode) {
    'check' {
        foreach ($patch in $Patches) {
            if (Test-GitApply @('--reverse', '--check', $patch.FullName)) {
                Write-Host "[OK] Patch applied: $($patch.Name)"
            } elseif (Test-GitApply @('--check', $patch.FullName)) {
                Write-Error "[FAIL] Patch NOT applied yet (cleanly applicable): $($patch.Name). Run: pwsh scripts/hmcl-patch.ps1 --apply"
                exit 1
            } else {
                Write-Error "[FAIL] Patch state drifted or conflicted for: $($patch.Name)"
                exit 1
            }
        }
        Write-Host "[OK] HMCL submodule ($PinnedCommit) has all $($Patches.Count) patch(es) cleanly applied."
        exit 0
    }

    'apply' {
        foreach ($patch in $Patches) {
            if (Test-GitApply @('--reverse', '--check', $patch.FullName)) {
                Write-Host "[SKIP] Patch already applied: $($patch.Name)"
                continue
            }
            if (-not (Test-GitApply @('--check', $patch.FullName))) {
                Write-Error "[FAIL] git apply --check failed for: $($patch.Name)"
                exit 1
            }
            & git -C $SubmoduleDir apply $patch.FullName
            if ($LASTEXITCODE -ne 0) {
                Write-Error "[FAIL] git apply failed for: $($patch.Name)"
                exit 1
            }
            Write-Host "[APPLIED] $($patch.Name)"
        }
        exit 0
    }

    'reverse' {
        $Reversed = [Array]::CreateInstance([System.IO.FileInfo], $Patches.Count)
        [Array]::Copy($Patches, $Reversed, $Patches.Count)
        [Array]::Reverse($Reversed)
        foreach ($patch in $Reversed) {
            if (Test-GitApply @('--check', $patch.FullName)) {
                Write-Host "[SKIP] Patch already reversed: $($patch.Name)"
                continue
            }
            if (-not (Test-GitApply @('--reverse', '--check', $patch.FullName))) {
                Write-Error "[FAIL] git apply --reverse --check failed for: $($patch.Name)"
                exit 1
            }
            & git -C $SubmoduleDir apply --reverse $patch.FullName
            if ($LASTEXITCODE -ne 0) {
                Write-Error "[FAIL] git apply --reverse failed for: $($patch.Name)"
                exit 1
            }
            Write-Host "[REVERSED] $($patch.Name)"
        }
        exit 0
    }
}
