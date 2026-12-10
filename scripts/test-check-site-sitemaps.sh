#!/usr/bin/env bash
# Tests for scripts/generate-scaladoc-sitemap.sh and scripts/check-site-sitemaps.sh (#2318), on a fake built site, and
# for its --starlight mode (#3784), on a fake version of the new site.
set -uo pipefail
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GEN="$REPO_ROOT/scripts/generate-scaladoc-sitemap.sh"
CHK="$REPO_ROOT/scripts/check-site-sitemaps.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
fails=0
expect() { # name expected-exit actual-exit
  if [ "$2" = "$3" ]; then echo "ok: $1"; else echo "FAIL: $1 (exit $3, wanted $2)"; fails=$((fails + 1)); fi
}
NS='xmlns="http://www.sitemaps.org/schemas/sitemap/0.9"'
site() { # dir: a good site
  mkdir -p "$1/scaladoc/org/llm4s/agent"
  : > "$1/scaladoc/index.html"; : > "$1/scaladoc/org/llm4s/agent/Agent.html"; : > "$1/scaladoc/org/llm4s/agent/Agent.js"
  printf '<urlset %s><url><loc>https://llm4s.org/</loc></url><url><loc>https://llm4s.org/guide/x.html</loc></url></urlset>' "$NS" > "$1/sitemap.xml"
  printf 'Sitemap: https://llm4s.org/sitemap.xml\nSitemap: https://llm4s.org/scaladoc-sitemap.xml\n' > "$1/robots.txt"
}

site "$WORK/a"; "$GEN" "$WORK/a" >/dev/null; expect "generate" 0 $?
grep -q 'scaladoc/org/llm4s/agent/Agent.html' "$WORK/a/scaladoc-sitemap.xml" && ! grep -q '\.js' "$WORK/a/scaladoc-sitemap.xml"; expect "only html pages listed" 0 $?
"$CHK" "$WORK/a" >/dev/null; expect "good site passes" 0 $?

site "$WORK/b"; "$GEN" "$WORK/b" >/dev/null
sed -i.bak 's#</urlset>#<url><loc>https://llm4s.org/scaladoc/org/X.html</loc></url></urlset>#' "$WORK/b/sitemap.xml"
"$CHK" "$WORK/b" >/dev/null; expect "scaladoc URL in sitemap.xml fails" 1 $?

site "$WORK/c"; "$GEN" "$WORK/c" >/dev/null
sed -i.bak 's#</urlset>#<url><loc>https://llm4s.org/image_assets/a.pdf</loc></url></urlset>#' "$WORK/c/sitemap.xml"
"$CHK" "$WORK/c" >/dev/null; expect "pdf in sitemap.xml fails" 1 $?

site "$WORK/d"; "$GEN" "$WORK/d" >/dev/null
MAX_URLS=1 "$CHK" "$WORK/d" >/dev/null; expect "too many URLs fails" 1 $?

site "$WORK/e"
"$CHK" "$WORK/e" >/dev/null; expect "missing scaladoc-sitemap.xml fails" 1 $?

site "$WORK/f"; "$GEN" "$WORK/f" >/dev/null; printf 'Sitemap: https://llm4s.org/sitemap.xml\n' > "$WORK/f/robots.txt"
"$CHK" "$WORK/f" >/dev/null; expect "robots.txt missing a sitemap fails" 1 $?

mkdir -p "$WORK/g"; "$GEN" "$WORK/g" >/dev/null 2>&1; expect "generate without scaladoc fails" 1 $?

# --starlight (#3784): one version of the new site, <root>/next/, with Starlight's sitemap-index.xml and sitemap-0.xml.
star() { # dir: a good version under $1/next/: two pages, a 404 page and a redirect, both sitemaps
  mkdir -p "$1/next/guide/x" "$1/next/old"
  printf '<html><head><title>Home</title></head></html>' > "$1/next/index.html"
  printf '<html><head><title>X</title></head></html>' > "$1/next/guide/x/index.html"
  printf '<html><head><title>404</title></head></html>' > "$1/next/404.html"
  printf '<html><head><meta http-equiv="refresh" content="0;url=/next/guide/x/"></head></html>' > "$1/next/old/index.html"
  printf '<sitemapindex %s><sitemap><loc>https://llm4s.org/next/sitemap-0.xml</loc></sitemap></sitemapindex>' "$NS" > "$1/next/sitemap-index.xml"
  printf '<urlset %s><url><loc>https://llm4s.org/next/</loc></url><url><loc>https://llm4s.org/next/guide/x/</loc></url></urlset>' "$NS" > "$1/next/sitemap-0.xml"
}
starlight() { "$CHK" --starlight "$1" /next/ >/dev/null 2>&1; }
star "$WORK/s1"; starlight "$WORK/s1"; expect "starlight: a good version passes" 0 $?
star "$WORK/s2"; rm "$WORK/s2/next/sitemap-index.xml"; starlight "$WORK/s2"; expect "starlight: no sitemap-index.xml fails" 1 $?
star "$WORK/s3"; sed -i.bak 's#</urlset>#<url><loc>https://llm4s.org/1.1/guide/x/</loc></url></urlset>#' "$WORK/s3/next/sitemap-0.xml"
starlight "$WORK/s3"; expect "starlight: another version's URL fails" 1 $?
star "$WORK/s4"; sed -i.bak 's#</urlset>#<url><loc>https://llm4s.org/next/gone/</loc></url></urlset>#' "$WORK/s4/next/sitemap-0.xml"
starlight "$WORK/s4"; expect "starlight: a page the version does not serve fails" 1 $?
star "$WORK/s5"; sed -i.bak 's#</urlset>#<url><loc>https://llm4s.org/next/old/</loc></url></urlset>#' "$WORK/s5/next/sitemap-0.xml"
starlight "$WORK/s5"; expect "starlight: a redirect listed fails" 1 $?
star "$WORK/s6"; mkdir -p "$WORK/s6/next/guide/y"; printf '<html><head><title>Y</title></head></html>' > "$WORK/s6/next/guide/y/index.html"
starlight "$WORK/s6"; expect "starlight: a page left out of the sitemaps fails" 1 $?
star "$WORK/s7"; MAX_URLS=1 "$CHK" --starlight "$WORK/s7" /next/ >/dev/null 2>&1; expect "starlight: too many URLs fails" 1 $?
star "$WORK/s8"; sed -i.bak 's#sitemap-0.xml#sitemap-9.xml#' "$WORK/s8/next/sitemap-index.xml"; starlight "$WORK/s8"; expect "starlight: a listed sitemap that is missing fails" 1 $?
star "$WORK/s9"; "$CHK" --starlight "$WORK/s9" next >/dev/null 2>&1; expect "starlight: a base that is not a folder is a usage error" 2 $?
[ "$fails" = 0 ] || { echo "$fails failed"; exit 1; }
