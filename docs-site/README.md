# Black Marlin docs site

Built with [Docusaurus](https://docusaurus.io), chosen for its built-in docs versioning.

One source builds two sites: the docs, at the root of docs.blackmarlin.dev, and the landing page
(`src/pages/index.js`) at blackmarlin.dev, which also serves `install.sh` and sends old
`blackmarlin.dev/docs/...` links to the same page on the docs site.

```bash
npm install
npm start                  # the docs, http://localhost:3000
npm run start:landing      # the landing page
npm run build              # the docs, into build/
npm run build:landing      # the landing page, into build-landing/ (after npm run build)
npm run version-docs 0.1   # freeze the current docs as version 0.1
```

Planned: CLI and config-key reference pages generated from the CLI's command definitions and
`marlin-metadata.json`, and Algolia DocSearch.
