// After both sites are built: blackmarlin.dev keeps a page at every old /docs/... address that
// sends the reader to the same page on docs.blackmarlin.dev, so links shared before the move
// (and the 0.1.0 READMEs on crates.io and Maven Central) still land on the right page.
//
//   node scripts/split-sites.js <docs build> <landing build>
const fs = require('fs');
const path = require('path');

const DOCS_URL = 'https://docs.blackmarlin.dev';
const [docsDir, landingDir] = process.argv.slice(2);
if (!docsDir || !landingDir) {
  console.error('Usage: node scripts/split-sites.js <docs build> <landing build>, '
    + 'after npm run build and npm run build:landing');
  process.exit(1);
}

function htmlPages(dir, base = '') {
  return fs.readdirSync(path.join(dir, base), {withFileTypes: true}).flatMap((entry) => {
    const file = path.posix.join(base, entry.name);
    if (entry.isDirectory()) {
      return entry.name === 'assets' ? [] : htmlPages(dir, file);
    }
    return entry.name.endsWith('.html') && file !== '404.html' ? [file] : [];
  });
}

const escape = (text) => text.replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;');

function redirectPage(url) {
  const href = escape(url);
  return `<!doctype html>
<html lang="en">
<meta charset="utf-8">
<title>This page moved to docs.blackmarlin.dev</title>
<link rel="canonical" href="${href}">
<meta name="robots" content="noindex">
<meta http-equiv="refresh" content="0; url=${href}">
<script>location.replace(${JSON.stringify(url)} + location.search + location.hash);</script>
<p>The Black Marlin docs moved to <a href="${href}">${href}</a>.</p>
</html>
`;
}

// a/b/index.html and a/b.html are both /a/b, as the docs link to them; index.html is /.
let written = 0;
for (const page of htmlPages(docsDir)) {
  const route = '/' + page.replace(/(^|\/)index\.html$/, '').replace(/\.html$/, '');
  const target = path.join(landingDir, 'docs', page);
  fs.mkdirSync(path.dirname(target), {recursive: true});
  fs.writeFileSync(target, redirectPage(DOCS_URL + route));
  written++;
}

// Anything else under /docs (a page renamed since) still crosses over, to the docs' own 404.
const notFound = path.join(landingDir, '404.html');
const crossOver = `<script>if (/^\\/docs(\\/|$)/.test(location.pathname)) location.replace(`
  + `${JSON.stringify(DOCS_URL)} + (location.pathname.slice(5) || '/') + location.search + location.hash);`
  + `</script>`;
fs.writeFileSync(notFound, fs.readFileSync(notFound, 'utf8').replace('<head>', '<head>' + crossOver));

// Each site's custom domain, for GitHub Pages; the docs are served from a branch, without Jekyll.
fs.writeFileSync(path.join(docsDir, 'CNAME'), 'docs.blackmarlin.dev\n');
fs.writeFileSync(path.join(docsDir, '.nojekyll'), '');
fs.writeFileSync(path.join(docsDir, 'README.md'), '# docs.blackmarlin.dev\n\nThe built Black Marlin docs. '
  + 'The source is [docs-site/](https://github.com/blackmarlin-dev/black-marlin/tree/main/docs-site) in '
  + 'blackmarlin-dev/black-marlin; every deploy replaces this branch, so change the docs there.\n');
fs.writeFileSync(path.join(landingDir, 'CNAME'), 'blackmarlin.dev\n');
console.log(`${written} pages on blackmarlin.dev/docs now send readers to ${DOCS_URL}`);
