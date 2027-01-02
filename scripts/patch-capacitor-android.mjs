import fs from 'node:fs';
import path from 'node:path';

const root = process.cwd();
const androidMainDir = path.join(root, 'android', 'app', 'src', 'main');
const javaRootDir = path.join(androidMainDir, 'java');
const resDir = path.join(androidMainDir, 'res');
const manifestPath = path.join(androidMainDir, 'AndroidManifest.xml');

if (!fs.existsSync(androidMainDir) || !fs.existsSync(manifestPath)) {
  console.log('[keepalive-patch] android/ directory not found yet. Run npx cap add android first.');
  process.exit(0);
}

let appId = 'com.signalstabilizer.pro';
const capCfgPath = path.join(root, 'capacitor.config.json');
if (fs.existsSync(capCfgPath)) {
  try {
    const parsedCfg = JSON.parse(fs.readFileSync(capCfgPath, 'utf8'));
    if (parsedCfg && typeof parsedCfg.appId === 'string' && /^[a-zA-Z0-9_]+(\.[a-zA-Z0-9_]+)+$/.test(parsedCfg.appId.trim())) {
      appId = parsedCfg.appId.trim();
    }
  } catch {}
}

let javaPkgDir = path.join(javaRootDir, ...appId.split('.'));
if (!fs.existsSync(path.join(javaPkgDir, 'MainActivity.java')) && fs.existsSync(javaRootDir)) {
  const findMainActivity = (dir) => {
    for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, ent.name);
      if (ent.isDirectory()) {
        const hit = findMainActivity(full);
        if (hit) return hit;
      } else if (ent.name === 'MainActivity.java') {
        return dir;
      }
    }
    return null;
  };
  const foundDir = findMainActivity(javaRootDir);
  if (foundDir) {
    javaPkgDir = foundDir;
    const relPkg = path.relative(javaRootDir, foundDir).split(path.sep).join('.');
    if (/^[a-zA-Z0-9_]+(\.[a-zA-Z0-9_]+)+$/.test(relPkg)) {
      appId = relPkg;
    }
  }
}

const copyJavaWithPkg = (srcPath, destName) => {
  if (!fs.existsSync(srcPath)) {
    throw new Error('[keepalive-patch] Missing source Java file: ' + srcPath);
  }
  let src = fs.readFileSync(srcPath, 'utf8');
  src = src.replace(/^package\s+[a-zA-Z0-9_.]+;/m, 'package ' + appId + ';');
  if (appId !== 'com.signalstabilizer.pro') {
    src = src.replace(/com\.signalstabilizer\.pro\.ACTION_/g, appId + '.ACTION_');
    src = src.replace(/com\.signalstabilizer\.pro\.action\./g, appId + '.action.');
  }
  fs.writeFileSync(path.join(javaPkgDir, destName), src, 'utf8');
};

fs.mkdirSync(javaPkgDir, { recursive: true });
copyJavaWithPkg(
  path.join(root, 'capacitor-android', 'KeepAliveForegroundService.java'),
  'KeepAliveForegroundService.java'
);
copyJavaWithPkg(
  path.join(root, 'capacitor-android', 'MainActivity.java'),
  'MainActivity.java'
);
copyJavaWithPkg(
  path.join(root, 'capacitor-android', 'KeepAlivePlugin.java'),
  'KeepAlivePlugin.java'
);
copyJavaWithPkg(
  path.join(root, 'capacitor-android', 'BootReceiver.java'),
  'BootReceiver.java'
);

const copyIfExists = (src, dest) => {
  if (!fs.existsSync(src)) return;
  fs.mkdirSync(path.dirname(dest), { recursive: true });
  fs.copyFileSync(src, dest);
};

// Notification small monochrome icon + full-color adaptive/large launcher icons matching this app's icon
copyIfExists(
  path.join(root, 'capacitor-android', 'res', 'drawable', 'ic_stat_signal_stabilizer.xml'),
  path.join(resDir, 'drawable', 'ic_stat_signal_stabilizer.xml')
);
copyIfExists(
  path.join(root, 'capacitor-android', 'res', 'drawable', 'ic_signal_stabilizer_fg.xml'),
  path.join(resDir, 'drawable', 'ic_signal_stabilizer_fg.xml')
);
copyIfExists(
  path.join(root, 'capacitor-android', 'res', 'drawable', 'ic_signal_stabilizer_bg.xml'),
  path.join(resDir, 'drawable', 'ic_signal_stabilizer_bg.xml')
);
copyIfExists(
  path.join(root, 'capacitor-android', 'res', 'values', 'ic_signal_stabilizer_colors.xml'),
  path.join(resDir, 'values', 'ic_signal_stabilizer_colors.xml')
);
copyIfExists(
  path.join(root, 'capacitor-android', 'res', 'mipmap-anydpi-v26', 'ic_launcher.xml'),
  path.join(resDir, 'mipmap-anydpi-v26', 'ic_launcher.xml')
);
copyIfExists(
  path.join(root, 'capacitor-android', 'res', 'mipmap-anydpi-v26', 'ic_launcher_round.xml'),
  path.join(resDir, 'mipmap-anydpi-v26', 'ic_launcher_round.xml')
);

const icon192 = path.join(root, 'www', 'pwa-192x192.png');
const icon512 = path.join(root, 'www', 'pwa-512x512.png');
const icon180 = path.join(root, 'www', 'apple-touch-icon.png');
copyIfExists(icon512, path.join(resDir, 'drawable', 'ic_signal_stabilizer_large.png'));

const mipmapDensityMap = [
  { dir: 'mipmap-mdpi', src: fs.existsSync(icon180) ? icon180 : icon192 },
  { dir: 'mipmap-hdpi', src: fs.existsSync(icon192) ? icon192 : icon512 },
  { dir: 'mipmap-xhdpi', src: fs.existsSync(icon192) ? icon192 : icon512 },
  { dir: 'mipmap-xxhdpi', src: fs.existsSync(icon512) ? icon512 : icon192 },
  { dir: 'mipmap-xxxhdpi', src: fs.existsSync(icon512) ? icon512 : icon192 },
];
for (const entry of mipmapDensityMap) {
  copyIfExists(entry.src, path.join(resDir, entry.dir, 'ic_launcher.png'));
  copyIfExists(entry.src, path.join(resDir, entry.dir, 'ic_launcher_round.png'));
}

let manifest = fs.readFileSync(manifestPath, 'utf8');
const requiredPermissions = [
  'android.permission.INTERNET',
  'android.permission.ACCESS_NETWORK_STATE',
  'android.permission.ACCESS_WIFI_STATE',
  'android.permission.CHANGE_NETWORK_STATE',
  'android.permission.CHANGE_WIFI_STATE',
  'android.permission.WAKE_LOCK',
  'android.permission.FOREGROUND_SERVICE',
  'android.permission.FOREGROUND_SERVICE_SPECIAL_USE',
  'android.permission.FOREGROUND_SERVICE_DATA_SYNC',
  'android.permission.RECEIVE_BOOT_COMPLETED',
  'android.permission.POST_NOTIFICATIONS',
  'android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS',
];

const manifestNoComments = manifest.replace(/<!--[\s\S]*?-->/g, '');
const missingPerms = requiredPermissions
  .filter((perm) => !manifestNoComments.includes(perm))
  .map((perm) => '    <uses-permission android:name="' + perm + '" />');

if (missingPerms.length > 0) {
  let inserted = false;
  manifest = manifest.replace(/(<!--[\s\S]*?-->)|(<application\b)/g, (m, comment, appTag) => {
    if (comment) return comment;
    if (!inserted && appTag) {
      inserted = true;
      return missingPerms.join('\n') + '\n\n    ' + appTag;
    }
    return m;
  });
}

const specialUseProperty =
  '            <property\n' +
  '                android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"\n' +
  '                android:value="persistent_network_signal_stabilizer" />\n';

const replaceLastApplicationClose = (xml, insertion) => {
  const closeIdx = xml.lastIndexOf('</application>');
  if (closeIdx === -1) {
    throw new Error('[keepalive-patch] AndroidManifest.xml missing </application> tag');
  }
  return xml.slice(0, closeIdx) + insertion + xml.slice(closeIdx);
};

if (!manifest.includes('KeepAliveForegroundService')) {
  const serviceBlock =
    '        <service\n' +
    '            android:name=".KeepAliveForegroundService"\n' +
    '            android:enabled="true"\n' +
    '            android:exported="false"\n' +
    '            android:stopWithTask="false"\n' +
    '            android:foregroundServiceType="specialUse|dataSync">\n' +
    specialUseProperty +
    '        </service>\n    ';
  manifest = replaceLastApplicationClose(manifest, serviceBlock);
} else {
  manifest = manifest.replace(
    /<service\b([^>]*KeepAliveForegroundService[^>]*?)(\/?)>([\s\S]*?<\/service>)?/m,
    (match, rawAttrs, selfClose, rest) => {
      let attrs = rawAttrs;
      if (/android:foregroundServiceType="[^"]*"/.test(attrs)) {
        attrs = attrs.replace(/android:foregroundServiceType="[^"]*"/, 'android:foregroundServiceType="specialUse|dataSync"');
      } else {
        attrs += '\n            android:foregroundServiceType="specialUse|dataSync"';
      }
      if (!/android:stopWithTask=/.test(attrs)) {
        attrs += '\n            android:stopWithTask="false"';
      }
      if (!/android:enabled=/.test(attrs)) {
        attrs += '\n            android:enabled="true"';
      }
      if (!/android:exported=/.test(attrs)) {
        attrs += '\n            android:exported="false"';
      }
      if (selfClose === '/') {
        return '<service' + attrs + '>\n' + specialUseProperty + '        </service>';
      }
      const body = rest || '';
      if (!body.includes('PROPERTY_SPECIAL_USE_FGS_SUBTYPE')) {
        return '<service' + attrs + '>\n' + specialUseProperty + body;
      }
      return '<service' + attrs + '>' + body;
    }
  );
}

if (!manifest.includes('BootReceiver')) {
  const receiverBlock =
    '        <receiver\n' +
    '            android:name=".BootReceiver"\n' +
    '            android:enabled="true"\n' +
    '            android:exported="true">\n' +
    '            <intent-filter>\n' +
    '                <action android:name="android.intent.action.BOOT_COMPLETED" />\n' +
    '                <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />\n' +
    '                <action android:name="android.intent.action.QUICKBOOT_POWERON" />\n' +
    '                <action android:name="' + appId + '.ACTION_RESTART_KEEPALIVE" />\n' +
    '                <action android:name="' + appId + '.ACTION_REPOST_NOTIFICATION" />\n' +
    '            </intent-filter>\n' +
    '        </receiver>\n    ';
  manifest = replaceLastApplicationClose(manifest, receiverBlock);
} else if (appId !== 'com.signalstabilizer.pro') {
  manifest = manifest
    .replace(/com\.signalstabilizer\.pro\.ACTION_RESTART_KEEPALIVE/g, appId + '.ACTION_RESTART_KEEPALIVE')
    .replace(/com\.signalstabilizer\.pro\.ACTION_REPOST_NOTIFICATION/g, appId + '.ACTION_REPOST_NOTIFICATION');
}

manifest = manifest.replace(/<activity\b([\s\S]*?)(\/?)>/g, (match, attrs, selfClose) => {
  if (!attrs.includes('MainActivity')) return match;
  let updated = attrs.replace(/\s+$/, '');
  if (!updated.includes('android:excludeFromRecents=')) {
    updated += '\n            android:excludeFromRecents="false"';
  }
  if (!updated.includes('android:alwaysRetainTaskState=')) {
    updated += '\n            android:alwaysRetainTaskState="true"';
  }
  if (!updated.includes('android:launchMode=')) {
    updated += '\n            android:launchMode="singleTask"';
  } else {
    updated = updated.replace(/android:launchMode="[^"]*"/, 'android:launchMode="singleTask"');
  }
  return '<activity' + updated + (selfClose === '/' ? ' />' : '>');
});

fs.writeFileSync(manifestPath, manifest, 'utf8');

// Normalize gradlew line endings and executable bit for Linux CI runners
const gradlewPath = path.join(root, 'android', 'gradlew');
if (fs.existsSync(gradlewPath)) {
  const gw = fs.readFileSync(gradlewPath, 'utf8').replace(/\r\n/g, '\n');
  fs.writeFileSync(gradlewPath, gw, 'utf8');
  try { fs.chmodSync(gradlewPath, 0o755); } catch {}
}

// Ensure Capacitor variables.gradle supports API 34+ & androidx.core >= 1.12.0
const variablesGradlePath = path.join(root, 'android', 'variables.gradle');
if (fs.existsSync(variablesGradlePath)) {
  let vars = fs.readFileSync(variablesGradlePath, 'utf8');
  vars = vars.replace(/compileSdkVersion\s*=\s*(\d+)/, (m, v) => Number(v) < 34 ? 'compileSdkVersion = 34' : m);
  vars = vars.replace(/targetSdkVersion\s*=\s*(\d+)/, (m, v) => Number(v) < 34 ? 'targetSdkVersion = 34' : m);
  vars = vars.replace(/androidxCoreVersion\s*=\s*'(\d+)\.(\d+)\.(\d+)'/, (m, maj, min) =>
    (Number(maj) < 1 || (Number(maj) === 1 && Number(min) < 12)) ? "androidxCoreVersion = '1.12.0'" : m
  );
  fs.writeFileSync(variablesGradlePath, vars, 'utf8');
}

const buildGradlePath = path.join(root, 'android', 'app', 'build.gradle');
if (fs.existsSync(buildGradlePath)) {
  const runNum = Number.parseInt(process.env.GITHUB_RUN_NUMBER || '0', 10);
  const nextVersionCode = Math.floor(Date.now() / 60000);
  const nextVersionName = Number.isFinite(runNum) && runNum > 0 ? '3.5.' + runNum : '3.5.0';
  let gradle = fs.readFileSync(buildGradlePath, 'utf8');
  gradle = gradle.replace(/\bversionCode\s+\d+/, 'versionCode ' + nextVersionCode);
  gradle = gradle.replace(/\bversionName\s+"[^"]*"/, 'versionName "' + nextVersionName + '"');
  gradle = gradle.replace(/\bcompileSdk(?:Version)?\s+(?:=\s*)?(\d+)/, (m, v) => Number(v) < 34 ? m.replace(v, '34') : m);
  gradle = gradle.replace(/\btargetSdk(?:Version)?\s+(?:=\s*)?(\d+)/, (m, v) => Number(v) < 34 ? m.replace(v, '34') : m);
  if (!gradle.includes("options.encoding = 'UTF-8'")) {
    gradle += "\ntasks.withType(JavaCompile).configureEach {\n    options.encoding = 'UTF-8'\n}\n";
  }
  fs.writeFileSync(buildGradlePath, gradle, 'utf8');
}

const requiredChecks = [
  path.join(javaPkgDir, 'MainActivity.java'),
  path.join(javaPkgDir, 'KeepAliveForegroundService.java'),
  path.join(javaPkgDir, 'KeepAlivePlugin.java'),
  path.join(javaPkgDir, 'BootReceiver.java'),
  path.join(resDir, 'drawable', 'ic_stat_signal_stabilizer.xml'),
];
for (const reqFile of requiredChecks) {
  if (!fs.existsSync(reqFile)) {
    throw new Error('[keepalive-patch] Missing required patched file: ' + reqFile);
  }
}
const patchedMainText = fs.readFileSync(path.join(javaPkgDir, 'MainActivity.java'), 'utf8');
const patchedPluginText = fs.readFileSync(path.join(javaPkgDir, 'KeepAlivePlugin.java'), 'utf8');
if (!patchedMainText.includes('registerPlugin(KeepAlivePlugin.class)') || !patchedMainText.includes('AndroidKeepAliveBridge')) {
  throw new Error('[keepalive-patch] Patched MainActivity.java is missing KeepAlivePlugin registration or AndroidKeepAliveBridge');
}
if (!patchedPluginText.includes('attachNativeKeepAliveBridgeFromBridge')) {
  throw new Error('[keepalive-patch] Patched KeepAlivePlugin.java is missing pre-load bridge hook');
}
if (!patchedMainText.includes('RENDERER_PRIORITY_IMPORTANT, false')) {
  throw new Error('[keepalive-patch] MainActivity.java renderer priority must not be waived');
}
const syncedPublicHtml = path.join(androidMainDir, 'assets', 'public', 'index.html');
if (fs.existsSync(syncedPublicHtml)) {
  const htmlText = fs.readFileSync(syncedPublicHtml, 'utf8');
  if (!htmlText.includes('KeepAliveNative') || !htmlText.includes('AndroidKeepAliveBridge')) {
    throw new Error('[keepalive-patch] Synced assets/public/index.html is missing native bridge client code');
  }
}
const finalManifestNoComments = manifest.replace(/<!--[\s\S]*?-->/g, '');
if (!finalManifestNoComments.includes('KeepAliveForegroundService') || !finalManifestNoComments.includes('android.permission.POST_NOTIFICATIONS') || !finalManifestNoComments.includes('dataSync') || !finalManifestNoComments.includes('PROPERTY_SPECIAL_USE_FGS_SUBTYPE') || !finalManifestNoComments.includes('RECEIVE_BOOT_COMPLETED') || !finalManifestNoComments.includes('BootReceiver')) {
  throw new Error('[keepalive-patch] AndroidManifest.xml missing required FGS/notification/boot declarations after patch');
}
if (/POST_NOTIFICATIONS[^>]*tools:node\s*=\s*"remove"/.test(finalManifestNoComments)) {
  throw new Error('[keepalive-patch] AndroidManifest.xml removes POST_NOTIFICATIONS permission');
}
if (/\/>\s*android:/.test(manifest) || /<service[^>]*\/>\s*<property/.test(manifest)) {
  throw new Error('[keepalive-patch] AndroidManifest.xml contains malformed self-closing tag after patch');
}
const patchedSvcText = fs.readFileSync(path.join(javaPkgDir, 'KeepAliveForegroundService.java'), 'utf8');
if (!patchedSvcText.includes('signal_stabilizer_keepalive_v7') || !patchedSvcText.includes('ACTION_REFRESH_NOTIFICATION') || !patchedSvcText.includes('ACTION_SWITCH_ROUTE') || !patchedSvcText.includes('getNotificationChannelImportance') || !patchedSvcText.includes('ensureForegroundNotificationAlive')) {
  throw new Error('[keepalive-patch] KeepAliveForegroundService.java missing v7 channel / refresh / switch-route action / importance diagnostic / watchdog');
}
console.log('[keepalive-patch] Patched Capacitor (' + appId + ') v3.5 AndroidManifest.xml, epoch-minutes versionCode, UTF-8 javac, KeepAlivePlugin pre-load bridge, BootReceiver, native services, and app/notification icons successfully.');
