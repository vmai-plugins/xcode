package digital.vmstudio.code.pc

import android.util.Base64
import org.json.JSONObject

internal enum class PcBuild(val label: String, val command: String) {
    GRADLE("Gradle debug APK", "& '.\\gradlew.bat' assembleDebug"),
    FLUTTER("Flutter debug APK", "& flutter.bat build apk --debug"),
    NPM("npm build", "& npm.cmd run build"),
}

internal data class PcProject(val path: String, val kind: String, val build: PcBuild?) {
    val name: String get() = path.substringAfterLast('\\')
}

internal data class PcWorkspace(val name: String, val projects: List<PcProject>, val processes: List<String>)

internal val pcDiscovery = """
    ${'$'}ErrorActionPreference = 'Stop'
    ${'$'}root = 'D:\Dev'
    function Test-PlainDirectory(${'$'}path) {
        ${'$'}item = Get-Item -LiteralPath ${'$'}path -Force -ErrorAction SilentlyContinue
        ${'$'}item -and ${'$'}item.PSIsContainer -and !(${'$'}item.Attributes -band [IO.FileAttributes]::ReparsePoint)
    }
    if (!(Test-PlainDirectory ${'$'}root)) { throw 'D:\Dev is missing, inaccessible, or a link.' }
    function Find-Projects(${'$'}folder, ${'$'}depth) {
        Get-ChildItem -LiteralPath ${'$'}folder -Directory | Where-Object {
            ${'$'}_.Name -notmatch '^\.|^(node_modules|vendor|build|dist|coverage)${'$'}' -and
            !(${'$'}_.Attributes -band [IO.FileAttributes]::ReparsePoint)
        } | Select-Object -First 100 | ForEach-Object {
            ${'$'}path = ${'$'}_.FullName
            ${'$'}build = ${'$'}null
            ${'$'}kind = 'Git'
            if ((Test-Path -LiteralPath (Join-Path ${'$'}path 'pubspec.yaml') -PathType Leaf) -and
                (Test-Path -LiteralPath (Join-Path ${'$'}path 'android\app\src\main\AndroidManifest.xml') -PathType Leaf)) {
                ${'$'}build = 'FLUTTER'
                ${'$'}kind = 'Flutter Android'
            } elseif ((Test-Path -LiteralPath (Join-Path ${'$'}path 'gradlew.bat') -PathType Leaf) -and
                (Test-Path -LiteralPath (Join-Path ${'$'}path 'app\src\main\AndroidManifest.xml') -PathType Leaf)) {
                ${'$'}build = 'GRADLE'
                ${'$'}kind = 'Android Gradle'
            } elseif (Test-Path -LiteralPath (Join-Path ${'$'}path 'package.json') -PathType Leaf) {
                ${'$'}kind = 'Node.js'
                ${'$'}package = Get-Item -LiteralPath (Join-Path ${'$'}path 'package.json')
                if (${'$'}package.Length -le 262144) {
                    try {
                        if ((Get-Content -LiteralPath ${'$'}package.FullName -Raw | ConvertFrom-Json).scripts.build) { ${'$'}build = 'NPM' }
                    } catch {}
                }
            }
            if (${'$'}kind -ne 'Git' -or (Test-Path -LiteralPath (Join-Path ${'$'}path '.git'))) {
                [PSCustomObject]@{ path = ${'$'}path; kind = ${'$'}kind; build = ${'$'}build }
            }
            if (${'$'}depth -gt 1 -and ${'$'}kind -eq 'Git') { Find-Projects ${'$'}path (${'$'}depth - 1) }
        }
    }
    ${'$'}projects = @(Find-Projects ${'$'}root 2 | Select-Object -First 100)
    ${'$'}processes = @(Get-Process -Name 'codex','claude','gemini','aider','opencode' -ErrorAction SilentlyContinue |
        Group-Object ProcessName | ForEach-Object { '{0} ({1})' -f ${'$'}_.Name, ${'$'}_.Count })
    @{ name = ${'$'}env:COMPUTERNAME; projects = ${'$'}projects; processes = ${'$'}processes } | ConvertTo-Json -Depth 4 -Compress
""".trimIndent()

internal const val pcProcesses = "Get-Process -Name 'codex','claude','gemini','aider','opencode' -ErrorAction SilentlyContinue | Group-Object ProcessName | ForEach-Object { '{0} ({1})' -f \$_.Name, \$_.Count }; exit 0"

internal fun readPcWorkspace(json: String): PcWorkspace {
    val result = JSONObject(json.trim())
    val projects = result.getJSONArray("projects")
    val processes = result.getJSONArray("processes")
    return PcWorkspace(
        result.getString("name"),
        List(projects.length()) { projects.getJSONObject(it) }.map { project ->
            PcProject(project.getString("path"), project.getString("kind"),
                PcBuild.entries.firstOrNull { it.name == project.optString("build") })
        }.sortedBy { it.path.lowercase() },
        List(processes.length(), processes::getString),
    )
}

internal fun pcPowerShell(script: String): String {
    val utf8 = "[Console]::OutputEncoding = [Text.UTF8Encoding]::new(\$false)\n\$ProgressPreference = 'SilentlyContinue'\n"
    val command = Base64.encodeToString((utf8 + script).toByteArray(Charsets.UTF_16LE), Base64.NO_WRAP)
    return "powershell.exe -NoProfile -NonInteractive -EncodedCommand $command"
}

internal fun pcBuildScript(project: PcProject, marker: String): String {
    val build = requireNotNull(project.build)
    val prefix = "D:\\Dev\\"
    require(project.path.startsWith(prefix, ignoreCase = true))
    val parts = project.path.substring(prefix.length).split('\\')
    require(parts.size in 1..2 && parts.all { part ->
        part.isNotBlank() && part == part.trimEnd(' ', '.') &&
            part.none { it in "/:*?\"<>|" || it.isISOControl() }
    })
    val literal = project.path.replace("'", "''")
    return """
        ${'$'}ErrorActionPreference = 'Stop'
        ${'$'}path = '${'$'}literal'
        ${'$'}current = Get-Item -LiteralPath ${'$'}path -Force
        while (${'$'}current -and ${'$'}current.FullName.Length -ge 6) {
            if (!(${'$'}current.Attributes -band [IO.FileAttributes]::Directory) -or (${'$'}current.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
                throw 'This project path contains a link or is no longer a directory.'
            }
            ${'$'}current = ${'$'}current.Parent
        }
        Set-Location -LiteralPath ${'$'}path
        ${build.command}
        ${'$'}code = ${'$'}LASTEXITCODE
        Write-Output ('$marker' + ${'$'}code)
        exit ${'$'}code
    """.trimIndent()
}
