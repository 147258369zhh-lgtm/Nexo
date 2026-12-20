function Get-NexoApkNativeLayout {
    param(
        [Parameter(Mandatory)][string]$Apk,
        [Parameter(Mandatory)][string]$BuildToolsDirectory
    )
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $alignmentOutput = & (Join-Path $BuildToolsDirectory 'zipalign.exe') -c -P 16 4 $Apk
    if ($LASTEXITCODE -ne 0) { throw "Final APK ZIP alignment failed: $alignmentOutput" }

    $nativeReport = [Collections.Generic.List[object]]::new()
    $archive = [IO.Compression.ZipFile]::OpenRead($Apk)
    try {
        $libraries = @($archive.Entries | Where-Object { $_.FullName -match '^lib/.+\.so$' })
        if ($libraries.Count -eq 0 -or ($libraries | Where-Object { $_.FullName -notlike 'lib/arm64-v8a/*' })) { throw 'Only ARM64 native libraries are allowed.' }
        foreach ($library in $libraries) {
            $stream = $library.Open(); $memory = [IO.MemoryStream]::new()
            try { $stream.CopyTo($memory); $bytes = $memory.ToArray() } finally { $stream.Dispose(); $memory.Dispose() }
            if ($bytes.Length -lt 64 -or [BitConverter]::ToUInt32($bytes, 0) -ne 0x464c457f -or $bytes[4] -ne 2 -or
                $bytes[5] -ne 1 -or [BitConverter]::ToUInt16($bytes, 18) -ne 183) { throw "Invalid ARM64 ELF: $($library.FullName)" }
            $headerOffset = [BitConverter]::ToUInt64($bytes, 32)
            $headerSize = [BitConverter]::ToUInt16($bytes, 54)
            $headerCount = [BitConverter]::ToUInt16($bytes, 56)
            if ($headerSize -lt 56 -or $headerCount -eq 0 -or $headerOffset + [uint64]$headerSize * $headerCount -gt $bytes.Length) { throw 'Invalid ELF program header table.' }
            $segments = [Collections.Generic.List[object]]::new()
            for ($index = 0; $index -lt $headerCount; $index++) {
                $offset = [int]($headerOffset + [uint64]$headerSize * $index)
                if ([BitConverter]::ToUInt32($bytes, $offset) -ne 1) { continue }
                $fileOffset = [BitConverter]::ToUInt64($bytes, $offset + 8)
                $address = [BitConverter]::ToUInt64($bytes, $offset + 16)
                $alignment = [BitConverter]::ToUInt64($bytes, $offset + 48)
                if ($alignment -lt 16384 -or ($alignment -band ($alignment - 1)) -ne 0 -or $fileOffset % 16384 -ne $address % 16384) {
                    throw "Native library is not compatible with 16 KiB pages: $($library.FullName)"
                }
                $segments.Add([pscustomobject]@{Alignment=$alignment;Offset=$fileOffset;VirtualAddress=$address})
            }
            if ($segments.Count -eq 0) { throw 'ELF has no loadable segments.' }
            $nativeReport.Add([pscustomobject]@{Path=$library.FullName;Bytes=$library.Length;LoadSegments=$segments})
        }
        $names = @($archive.Entries | ForEach-Object FullName)
        foreach ($required in @('libquickjsjni.so','libsherpa-onnx-jni.so','libonnxruntime.so','libnexo_smart_turn.so','libiris_llama.so','libiris_mnn.so','liblitertlm_jni.so','libnexo_pty.so')) {
            if ('lib/arm64-v8a/' + $required -notin $names) { throw "Required runtime is missing: $required" }
        }
    } finally { $archive.Dispose() }
    return $nativeReport
}
