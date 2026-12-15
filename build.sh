#!/usr/bin/env bash
set -e
mkdir -p app/libs

ANDROID_NDK_VERSION=$(awk -F '"' '/ndkVersion/ {print $2}' app/build.gradle)
if [ -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]; then
    "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --install "ndk;${ANDROID_NDK_VERSION}"
fi
ANDROID_NDK_HOME=$ANDROID_HOME/ndk/${ANDROID_NDK_VERSION}
GOMOBILE_VERSION="v0.0.0-20260611195102-4dd8f1dbf5d2"
OUT_DIR=$(realpath app/libs)
WORK_DIR=/tmp/airplaylib

# use canonical path for fdroid
rm -rf $WORK_DIR && mkdir -p $WORK_DIR
cp -a doubletake $WORK_DIR
cd $WORK_DIR/doubletake/doubletake
go install "golang.org/x/mobile/cmd/gomobile@${GOMOBILE_VERSION}"
go install "golang.org/x/mobile/cmd/gobind@${GOMOBILE_VERSION}"
export PATH="$(go env GOPATH)/bin:$PATH"
grep -q "^toolchain " go.mod || sed -i '/^go /a toolchain go1.25.10' go.mod

# android support
sed -i 's|\*ScreenCapture|io.Reader|' internal/airplay/mirror.go
ln -sfn ../airplaylib airplaylib
ln -sf ../../../patches.go internal/airplay/patches.go
ln -sf ../../../airplay1.go internal/airplay/airplay1.go

# receiver hashes the ECDH secret into the stream key when pairing produced one
sed -i 's|deriveStreamMasterKey(c.fpAesKey, sharedSecret(c.PairKeys), c.encrypted)|deriveStreamMasterKey(c.fpAesKey, sharedSecret(c.PairKeys), true)|' internal/airplay/fairplay.go
sed -i 's|if c.encrypted \&\& len(sharedSecret(c.PairKeys)) > 0 {|if len(sharedSecret(c.PairKeys)) > 0 {|' internal/airplay/fairplay.go
sed -i 's|return fmt.Errorf("SETUP response omitted eventPort")|if !modernControlSetup { dbg("[EVENT] receiver omitted eventPort, continuing without event channel"); return nil }\n\t\treturn fmt.Errorf("SETUP response omitted eventPort")|' internal/airplay/mirror.go

# some legacy receivers advertise an eventPort that nothing listens on (in either SETUP response); the event channel is optional for them
sed -i 's|return fmt.Errorf("connect receiver event channel: %w", err)|if !modernControlSetup { dbg("[EVENT] audio event port refused (%v), continuing without event channel", err); receiverEventPort = -1; return nil }\n\t\t\treturn fmt.Errorf("connect receiver event channel: %w", err)|' internal/airplay/mirror.go
sed -i 's|return nil, fmt.Errorf("connect receiver event channel: %w", err)|if modernControlSetup { return nil, fmt.Errorf("connect receiver event channel: %w", err) }\n\t\t\tdbg("[EVENT] video event port refused (%v), continuing without event channel", err)|' internal/airplay/mirror.go
[ "$(grep -c "event port refused" internal/airplay/mirror.go)" = 2 ] || { echo "event channel patch did not apply" >&2; exit 1; }

# surface SETUP responses and channel state in the app's log screen
sed -i 's|^func dbg(format string, args ...interface{}) {|// DebugHook also receives every debug line.\nvar DebugHook func(string)\n\nfunc dbg(format string, args ...interface{}) {\n\tif DebugHook != nil {\n\t\tDebugHook(fmt.Sprintf(format, args...))\n\t}|; s|^import "log"|import (\n\t"fmt"\n\t"log"\n)|' internal/airplay/debug.go

# might rewrite entire thing
go get -tool "golang.org/x/mobile/cmd/gobind@${GOMOBILE_VERSION}"
gomobile bind -v -trimpath -ldflags="-buildid= -extldflags=-Wl,-z,max-page-size=16384" -target android -androidapi 26 -o $OUT_DIR/airplaylib.aar ./airplaylib/ # -overlay $(realpath ../overlay.json)
