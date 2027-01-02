/*
 * Publishes builds already on the mirrors to the release folders: a build found by its commit (or
 * tag) in test-builds or nightlies is hard linked into releases, or into snapshots for an alpha.
 * It replaces the MIRROR-RELEASE and MIRROR-PreRelease freestyle jobs.
 *
 * Every selected platform must have a matching build and no release of that name yet
 * (unless OVERWRITE is on), and all are checked before anything is linked, so that a release is not
 * left half published. Of several uploads of one build, whose names differ only in date and build
 * number, the one with the highest build number is taken. If a link fails, the files added before it are removed again; files that
 * OVERWRITE replaced stay replaced. DRY_RUN does the checks and lists the links without making them.
 */

import groovy.transform.Field

// Only SSH to the mirrors is needed, not a workspace
@Field final String AGENT_LABEL = 'Linux-VM-1-Leaseweb'
@Field final String DOWNLOADS = '/var/www/downloads'
@Field final String TAG_REPOSITORY = 'https://github.com/xbmc/xbmc.git'

/*
 * What each COPY_ parameter publishes: the build's folder under test-builds or nightlies, the end
 * of its file name, and where it goes under releases. Nightlies may lack a testBuildsOnly file.
 * {common}, {ios}, {tvos}, {webos} and {uwp}
 * are the release's name for the platform.
 */
@Field final Map PLATFORMS = [
  COPY_ANDROID_ARM: [[dir: 'android/arm', match: 'armeabi-v7a.apk', dest: 'android/arm/{common}-armeabi-v7a.apk']],
  COPY_ANDROID_ARM64: [[dir: 'android/arm64-v8a', match: 'arm64-v8a.apk',
                        dest: 'android/arm64-v8a/{common}-arm64-v8a.apk']],
  COPY_ANDROID_X86: [[dir: 'android/x86', match: 'x86.apk', dest: 'android/x86/{common}-x86.apk']],
  COPY_WIN32: [[dir: 'windows/win32', match: '.exe', dest: 'windows/win32/{common}-x86.exe'],
               [dir: 'windows/win32', match: '.pdb', dest: 'windows/win32/{common}-x86.pdb', testBuildsOnly: true]],
  COPY_WIN64: [[dir: 'windows/win64', match: '.exe', dest: 'windows/win64/{common}-x64.exe'],
               [dir: 'windows/win64', match: '.pdb', dest: 'windows/win64/{common}-x64.pdb', testBuildsOnly: true]],
  COPY_WINARM64: [[dir: 'windows/winarm64', match: '.exe', dest: 'windows/winarm64/{common}-arm64.exe'],
                  [dir: 'windows/winarm64', match: '.pdb', dest: 'windows/winarm64/{common}-arm64.pdb', testBuildsOnly: true]],
  COPY_WIN_UWP: [[dir: 'windows/uwp64', match: '-x64.msix', dest: 'windows/UWP/{uwp}-x64.msix'],
                 [dir: 'windows/uwp64', match: '-x64.appxsym', dest: 'windows/UWP/{uwp}-x64.appxsym']],
  COPY_OSX64: [[dir: 'osx/x86_64', match: '-x86_64.dmg', dest: 'osx/x86_64/{common}-x86_64.dmg']],
  COPY_OSXARM64: [[dir: 'osx/arm64', match: '-arm64.dmg', dest: 'osx/arm64/{common}-arm64.dmg']],
  COPY_IOS64: [[dir: 'darwin/ios-arm64', match: '-ios64.deb', dest: 'darwin/ios-arm64/{ios}_iphoneos-arm64.deb']],
  COPY_TVOS: [[dir: 'darwin/tvos', match: '-tvos.deb', dest: 'darwin/tvos/{tvos}-tvos.deb']],
  COPY_WEBOS: [[dir: 'webos', match: '_arm.ipk', dest: 'webos/{webos}.ipk']],
]

@Field final List RELEASE_TYPES = ['final', 'alpha', 'beta', 'rc']

// What a build is looked for and linked as. A release state shared by the stages.
@Field Map release = [:]

def call() {
  pipeline {
    agent {
      label AGENT_LABEL
    }
    options {
      disableConcurrentBuilds()
      buildDiscarder(logRotator(numToKeepStr: '50'))
    }
    parameters {
      choice(name: 'RELEASE_TYPE', choices: RELEASE_TYPES,
          description: 'final is published to releases, alpha to snapshots, beta and rc to releases.')
      string(name: 'VERSION_NUMBER', defaultValue: '', trim: true, description: 'The version number (e.g. 22.0).')
      string(name: 'CODENAME', defaultValue: '', trim: true, description: 'Codename of the release (e.g. Piers).')
      string(name: 'PRERELEASE_NUMBER', defaultValue: '', trim: true,
          description: 'Alpha, beta or rc number (e.g. 1). Leave empty for a final release.')
      string(name: 'GIT_HASH', defaultValue: '', trim: true,
          description: 'The commit of the builds to publish (7 to 40 hex digits). Give this or TAG.')
      string(name: 'TAG', defaultValue: '', trim: true,
          description: 'A tag of xbmc/xbmc to publish the builds of, instead of GIT_HASH.')
      choice(name: 'SOURCE', choices: ['test-builds', 'nightlies'],
          description: 'Where the builds are: manual builds are in test-builds, timer builds in nightlies.')
      booleanParam(name: 'DRY_RUN', defaultValue: false,
          description: 'Check the files on the mirrors and list what would be published, without publishing.')
      booleanParam(name: 'OVERWRITE', defaultValue: false,
          description: 'Replace a release file of the same name instead of failing.')
      booleanParam(name: 'COPY_ANDROID_ARM', defaultValue: false, description: 'Publish the Android ARM build.')
      booleanParam(name: 'COPY_ANDROID_ARM64', defaultValue: false, description: 'Publish the Android ARM64 build.')
      booleanParam(name: 'COPY_ANDROID_X86', defaultValue: false,
          description: 'Publish the Android x86 build.')
      booleanParam(name: 'COPY_WIN32', defaultValue: false, description: 'Publish the Windows 32 bit build.')
      booleanParam(name: 'COPY_WIN64', defaultValue: false, description: 'Publish the Windows 64 bit build.')
      booleanParam(name: 'COPY_WINARM64', defaultValue: false, description: 'Publish the Windows ARM64 build.')
      booleanParam(name: 'COPY_WIN_UWP', defaultValue: false, description: 'Publish the Windows UWP build.')
      booleanParam(name: 'COPY_OSX64', defaultValue: false, description: 'Publish the macOS x86_64 build.')
      booleanParam(name: 'COPY_OSXARM64', defaultValue: false, description: 'Publish the macOS ARM64 build.')
      booleanParam(name: 'COPY_IOS64', defaultValue: false, description: 'Publish the iOS build.')
      booleanParam(name: 'COPY_TVOS', defaultValue: false, description: 'Publish the tvOS build.')
      booleanParam(name: 'COPY_WEBOS', defaultValue: false, description: 'Publish the webOS build.')
    }
    stages {
      stage('Check') {
        steps {
          script {
            Map values = settings(params)
            if (values.TAG) {
              values.GIT_HASH = resolveTag(values.TAG)
            }
            release = values + [plan: plan(values)]
            currentBuild.displayName = "${values.VERSION_NUMBER}-${values.CODENAME}" +
                (values.RELEASE_TYPE == 'final' ? '' : "_${values.RELEASE_TYPE}${values.PRERELEASE_NUMBER}") +
                "-#${env.BUILD_NUMBER}" + (values.DRY_RUN ? ' (dry run)' : '')
          }
        }
      }
      stage('Publish') {
        steps {
          script {
            sshPublisher(failOnError: true, publishers: [
              sshPublisherDesc(configName: 'Mirrors', verbose: true, transfers: [
                sshTransfer(execCommand: remoteScript(release), execTimeout: 120000),
              ]),
            ])
          }
        }
      }
    }
  }
}

/** The parameters as plain strings and booleans, checked. A bad value fails the build before anything is touched. */
Map settings(def params) {
  Map values = [:]
  ['RELEASE_TYPE', 'VERSION_NUMBER', 'CODENAME', 'PRERELEASE_NUMBER', 'GIT_HASH', 'TAG', 'SOURCE'].each { String name ->
    values[name] = (params[name] ?: '').toString().trim()
  }
  ['DRY_RUN', 'OVERWRITE'].plus(PLATFORMS.keySet()).each { String name ->
    values[name] = params[name] != null && params[name].toString() == 'true'
  }
  values.RELEASE_TYPE = values.RELEASE_TYPE ?: 'final'
  values.SOURCE = values.SOURCE ?: 'test-builds'

  if (!(values.RELEASE_TYPE in RELEASE_TYPES)) {
    error("RELEASE_TYPE must be one of ${RELEASE_TYPES.join(', ')}")
  }
  if (!(values.SOURCE in ['test-builds', 'nightlies'])) {
    error('SOURCE must be test-builds or nightlies')
  }
  if (!(values.VERSION_NUMBER ==~ /[0-9]+(\.[0-9]+)*/)) {
    error('VERSION_NUMBER must be a version number such as 22.0')
  }
  if (!(values.CODENAME ==~ /[A-Za-z][A-Za-z0-9]*/)) {
    error('CODENAME must be letters and digits, such as Piers')
  }
  if (values.RELEASE_TYPE == 'final' ? values.PRERELEASE_NUMBER : !(values.PRERELEASE_NUMBER ==~ /[0-9]+/)) {
    error('PRERELEASE_NUMBER is the alpha, beta or rc number, and must be empty for a final release')
  }
  if (values.GIT_HASH && values.TAG) {
    error('Give GIT_HASH or TAG, not both')
  }
  if (!values.GIT_HASH && !values.TAG) {
    error('Give the GIT_HASH or the TAG to publish')
  }
  if (values.GIT_HASH && !(values.GIT_HASH ==~ /[0-9a-fA-F]{7,40}/)) {
    error('GIT_HASH must be 7 to 40 hex digits')
  }
  if (values.TAG && !(values.TAG ==~ /[A-Za-z0-9][A-Za-z0-9._~+-]*/)) {
    error('TAG has characters a tag name does not')
  }
  if (!PLATFORMS.keySet().any { values[it] }) {
    error('Select at least one platform to publish')
  }
  return values
}

/** The commit a tag of xbmc/xbmc points to, whether the tag is annotated or not. */
String resolveTag(String tag) {
  String refs = sh(returnStdout: true,
      script: "git ls-remote ${TAG_REPOSITORY} 'refs/tags/${tag}' 'refs/tags/${tag}^{}'").trim()
  List lines = refs ? refs.readLines() : []
  // An annotated tag lists the commit it points to under ^{}
  String line = lines.find { it.endsWith('^{}') } ?: lines.find { true }
  if (!line) {
    error("Tag ${tag} was not found in ${TAG_REPOSITORY}")
  }
  return line.tokenize()[0]
}

/** What the platforms' files are called in this release. */
Map names(Map values) {
  String version = values.VERSION_NUMBER
  if (values.RELEASE_TYPE == 'final') {
    String common = "kodi-${version}-${values.CODENAME}"
    return [common: common, ios: "org.xbmc.kodi-ios_${version}", tvos: "org.xbmc.kodi-tvos_${version}",
            webos: "org.xbmc.kodi-webos_${version}", uwp: "${common}_${version}.0.0"]
  }
  String type = values.RELEASE_TYPE
  String number = values.PRERELEASE_NUMBER
  String letter = type == 'rc' ? 'rc' : type.substring(0, 1)
  String common = "kodi-${version}-${values.CODENAME}_${type}${number}"
  return [common: common, ios: "org.xbmc.kodi-ios_${version}~${letter}${number}",
          tvos: "org.xbmc.kodi-tvos_${version}~${letter}${number}",
          webos: "org.xbmc.kodi-webos_${version}~${letter}${number}", uwp: common]
}

/** The files to publish: where each is looked for and what it becomes under the release folder. */
List plan(Map values) {
  Map names = names(values)
  List files = []
  PLATFORMS.each { String name, List rows ->
    if (values[name]) {
      rows.each { Map row ->
        String dest = row.dest
        names.each { String key, String value -> dest = dest.replace("{${key}}".toString(), value) }
        files << [dir: row.dir, match: row.match, dest: dest,
                  optional: row.testBuildsOnly == true && values.SOURCE == 'nightlies']
      }
    }
  }
  return files
}

/** The commands the mirrors run: check every file first, then link them. */
String remoteScript(Map values) {
  String target = values.RELEASE_TYPE == 'alpha' ? 'snapshots' : 'releases'
  // Nightlies keep a folder per branch inside each platform's
  int depth = values.SOURCE == 'nightlies' ? 2 : 1
  List lines = [
    'set -u',
    "SRC='${DOWNLOADS}/${values.SOURCE}'",
    "DEST='${DOWNLOADS}/${target}'",
    "HASH='${values.GIT_HASH.take(7).toLowerCase()}'",
    "DRY_RUN=${values.DRY_RUN}",
    "OVERWRITE=${values.OVERWRITE}",
    'status=0',
    'from=()',
    'to=()',
    // Prints the highest build number of several uploads of one build, or fails for different builds
    'newest() {',
    """  local tail='(-([0-9]+))?((-(armeabi-v7a|arm64-v8a|x86_64|x86|x64|arm64|ios64|tvos)|_arm)\\.[a-z]+)\$'""".toString(),
    '  local file name key number first="" best="" max=-1 tie=',
    '  while IFS= read -r file; do',
    '    name="${file##*/}"',
    '    [[ $name =~ $tail ]] || return 1',
    '    number="${BASH_REMATCH[2]:-0}"',
    '    key="${name%"${BASH_REMATCH[0]}"}${BASH_REMATCH[3]}"',
    '    [[ $key =~ ^(.*[-_])[0-9]{8}-(.*)$ ]] && key="${BASH_REMATCH[1]}${BASH_REMATCH[2]}"',
    '    [ -z "$first" ] && first="$key"',
    '    [ "$key" = "$first" ] || return 1',
    '    if [ "$number" -gt "$max" ]; then',
    '      max="$number"; best="$file"; tie=',
    '    elif [ "$number" -eq "$max" ]; then',
    '      tie=1',
    '    fi',
    '  done <<< "$1"',
    '  [ -z "$tie" ] && printf "%s" "$best"',
    '}',
    'check() {',
    '  local dir="$1" match="$2" dest="$3" optional="${4:-}" found count best',
    "  found=\$(find \"\$SRC/\$dir\" -maxdepth ${depth} -type f -name \"*\${HASH}*\${match}\" 2>/dev/null)",
    '  count=$(printf "%s" "$found" | grep -c .)',
    '  if [ "$count" -eq 0 ] && [ -n "$optional" ]; then',
    '    echo "No file named *${HASH}*${match} in $SRC/$dir, leaving it out"',
    '    return',
    '  fi',
    '  if [ "$count" -gt 1 ] && best=$(newest "$found"); then',
    '    echo "Taking ${best##*/}, the newest of:"; printf "%s\\n" "$found"',
    '    found="$best"; count=1',
    '  fi',
    '  if [ "$count" -ne 1 ]; then',
    '    echo "ERROR: $count files named *${HASH}*${match} in $SRC/$dir"',
    '    printf "%s\\n" "$found"',
    '    status=1; return',
    '  fi',
    '  if [ -e "$DEST/$dest" ] && [ "$OVERWRITE" != true ]; then',
    '    echo "ERROR: $DEST/$dest exists already"',
    '    status=1; return',
    '  fi',
    '  if [ ! -d "$(dirname "$DEST/$dest")" ]; then',
    '    echo "ERROR: $(dirname "$DEST/$dest") does not exist"',
    '    status=1; return',
    '  fi',
    '  if [ ! -w "$(dirname "$DEST/$dest")" ]; then',
    '    echo "ERROR: $(dirname "$DEST/$dest") is not writable"',
    '    status=1; return',
    '  fi',
    '  from+=("$found")',
    '  to+=("$DEST/$dest")',
    '}',
  ]
  values.plan.each { Map file ->
    lines << "check '${file.dir}' '${file.match}' '${file.dest}'${file.optional ? ' optional' : ''}".toString()
  }
  lines += [
    'made=()',
    'if [ "$status" -ne 0 ]; then',
    '  echo "Nothing was published"',
    '  exit 1',
    'fi',
    'for i in "${!from[@]}"; do',
    '  if [ "$DRY_RUN" = true ]; then',
    '    echo "would link ${from[$i]} -> ${to[$i]}"',
    '    continue',
    '  fi',
    '  new=true',
    '  [ -e "${to[$i]}" ] && new=false',
    '  force=',
    '  [ "$OVERWRITE" = true ] && force=-f',
    '  if ! ln $force "${from[$i]}" "${to[$i]}"; then',
    '    echo "ERROR: could not link ${from[$i]} -> ${to[$i]}"',
    '    for link in ${made[@]+"${made[@]}"}; do',
    '      rm -f "$link" && echo "removed $link"',
    '    done',
    '    exit 1',
    '  fi',
    '  [ "$new" = true ] && made+=("${to[$i]}")',
    '  echo "${from[$i]} -> ${to[$i]}"',
    'done',
    'exit 0',
  ]
  return lines.join('\n')
}
