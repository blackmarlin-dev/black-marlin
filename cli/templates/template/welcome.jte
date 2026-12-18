@param String name

@template.layout(title = "Welcome", content = @`
    <h1>Hello, ${name}!</h1>
    <p>Rendered from src/main/jte/welcome.jte. Return View.of("welcome").with("name", name) from a route.</p>
`)
