#!/usr/bin/env bash
#
# Installs the optional compression libraries (zstjd, brotjli) into the local Maven repository
# (~/.m2) so Dreft can build. Nothing is published anywhere; this only writes to ~/.m2.
#
#   scripts/install-compression-libs.sh [zstjd=<src-dir|jar>] [brotjli=<src-dir|jar>]
#
# Each argument is either a source checkout (built with `mvn install`) or a prebuilt jar
# (installed with `mvn install:install-file`). Defaults: ../zstjd and ../brotjli checkouts.
set -euo pipefail

cd "$(dirname "$0")/.."

ZSTJD="../zstjd"
BROTJLI="../brotjli"
for arg in "$@"; do
	case "$arg" in
		zstjd=*) ZSTJD="${arg#zstjd=}" ;;
		brotjli=*) BROTJLI="${arg#brotjli=}" ;;
		*) echo "usage: $0 [zstjd=<src-dir|jar>] [brotjli=<src-dir|jar>]" >&2; exit 2 ;;
	esac
done

install_one() {
	local group="$1" artifact="$2" version="$3" src="$4"
	if [ -d "$src" ]; then
		echo "==> Building and installing $artifact from source: $src"
		(cd "$src" && mvn -q -B install -DskipTests)
	elif [ -f "$src" ]; then
		echo "==> Installing $artifact from jar: $src"
		mvn -q -B install:install-file -Dfile="$src" -DgroupId="$group" -DartifactId="$artifact" \
			-Dversion="$version" -Dpackaging=jar -DgeneratePom=true
	else
		echo "error: $artifact: '$src' is neither a source directory nor a jar" >&2
		exit 1
	fi
}

install_one org.zstjd zstjd 0.2.0 "$ZSTJD"
install_one com.brotjli brotjli 0.2.0 "$BROTJLI"
echo "==> Done. Run: mvn test"
