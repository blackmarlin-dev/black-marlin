# {{name}}

A Black Marlin workspace: one repository and one Gradle build for several apps and the libraries
they share.

| Folder | What's in it |
| --- | --- |
| `apps/` | Services, each a Black Marlin app with its own `marlin.yml`. `marlin g app <name>` adds one. |
| `libs/` | Libraries of modules the apps import. `marlin g library <name> --into apps/<app>` adds one. |
| `build-logic/` | `marlin.app` and `marlin.library`: Java, the processor and JUnit, shared by every project. |
| `gradle/libs.versions.toml` | The Black Marlin and JUnit versions everything builds with. |

```bash
marlin g app orders                       # apps/orders
marlin g library auth --into apps/orders  # libs/auth, imported by orders' AppModule
marlin dev                                # every app, each on its own port
marlin dev --project apps/orders          # one app
./gradlew build                           # build and test everything
```

Inside `apps/orders` or `libs/auth`, every marlin command works as in a single app: `marlin add`,
`marlin g`, `marlin routes`.
