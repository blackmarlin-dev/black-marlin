# {{name}}

A [Black Marlin](https://github.com/blackmarlin-dev/black-marlin) app.

```bash
marlin dev            # run with the dev profile and restart on changes
marlin test           # run the tests
marlin routes         # list routes
marlin build          # build a distribution in build/install
```

- Dev UI: http://localhost:6275/_marlin
- API docs: http://localhost:6275/docs
- Health: http://localhost:6275/health

Configuration lives in `src/main/resources/application*.yml`; secrets go in `.env`
(copy `.env.example`).
