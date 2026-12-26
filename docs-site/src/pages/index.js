import React from 'react';
import Layout from '@theme/Layout';
import Link from '@docusaurus/Link';
import CodeBlock from '@theme/CodeBlock';
import useBaseUrl from '@docusaurus/useBaseUrl';

const features = [
  {title: 'NestJS structure, in Java', text: 'Modules, controllers, providers and guards. Module boundaries are checked when you build.'},
  {title: 'Wiring you can read', text: 'An annotation processor writes plain Java. No runtime proxies, no classpath scanning, no reflection in the wiring.'},
  {title: 'A CLI that knows your app', text: 'Generate resources, list routes, draw the module graph and explain any module, from a fast Rust binary.'},
  {title: 'Developer joy built in', text: 'Profiles and .env without extra libraries, Swagger UI at /docs, a Dev UI at /_marlin, restart on change.'},
  {title: 'First-class agentic', text: 'Run AI agents with tools in your app, expose them over MCP, and let coding agents drive the CLI.'},
  {title: 'Java 25, virtual threads', text: 'Plain blocking code on virtual threads. Final language features only, so nothing needs --enable-preview.'},
];

const sample = `@Module(controllers = UsersController.class,
        providers = {UsersService.class, UsersRepository.class})
public final class UsersModule {}

@Controller("/users")
public class UsersController {
    private final UsersService users;

    public UsersController(UsersService users) {
        this.users = users;
    }

    @Get("/{id}")
    public User findOne(@Param UUID id) {
        return users.findById(id);
    }
}`;

export default function Home() {
  return (
    <Layout title="Black Marlin" description="A Java 25 framework: NestJS-style structure, readable compile-time wiring, a CLI that knows your app.">
      <header className="hero hero--marlin">
        <div className="container text--center">
          <img src={useBaseUrl('img/marlin-leap-dark.svg')} alt="" width="180" height="118" />
          <h1 className="hero__title">Black Marlin</h1>
          <p className="hero__subtitle">
            Express-simple to start, structured when you grow. Wiring you can read. A CLI that knows your app.
          </p>
          <Link className="button button--primary button--lg" to="/docs/introduction/getting-started">Get started</Link>
        </div>
      </header>
      <main className="container">
        <section className="features">
          {features.map((f) => (
            <div key={f.title} className="feature">
              <h3>{f.title}</h3>
              <p>{f.text}</p>
            </div>
          ))}
        </section>
        <section style={{paddingBottom: '3rem'}}>
          <CodeBlock language="java" title="UsersModule.java">{sample}</CodeBlock>
        </section>
      </main>
    </Layout>
  );
}
