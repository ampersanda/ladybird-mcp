import { createServer } from 'node:http';

const pages = {
  '/': `<title>Home</title>
    <h1>Fixture</h1>
    <label for=name>Name</label><input id=name>
    <input type=password aria-label=Secret value=hunter2>
    <button onclick="document.title = document.querySelector('#name').value; console.log('clicked', document.title)">Go</button>
    <select id=size aria-label=Size><option>Small<option>Large</select>
    <input type=file id=file aria-label=Attachment>
    <button onclick="document.title = prompt('Your name?')">Ask</button>
    <button onclick="setTimeout(() => document.querySelector('#late').textContent = 'finally here', 300)">Later</button>
    <p id=late></p>
    <p style="display:none">hidden text</p>
    <div style="visibility:hidden;cursor:pointer" onclick="">hidden text too <b style="visibility:visible">but not this</b></div>
    <a href="/two">Second page</a> <a href="/two" target=_blank>New tab</a>
    <div id=host></div>
    <iframe src="/frame"></iframe>
    <div style="position:relative"><button>Covered</button><div id=cover style="position:absolute;inset:0;background:red"></div></div>
    <script>
      document.querySelector('#host').attachShadow({ mode: 'open' }).innerHTML = '<button onclick="document.title=\\'shadow\\'">In shadow</button>';
    </script>`,
  '/two': '<title>Two</title><h1>Second</h1>',
  '/frame': '<button onclick="this.textContent = \'Pressed\'">In frame</button>',
};

export async function startFixture() {
  const seen = { cookie: undefined };
  const server = createServer((request, response) => {
    if (request.url === '/two') seen.cookie = request.headers.cookie;
    const page = pages[request.url];
    response.writeHead(page ? 200 : 404, { 'content-type': 'text/html', 'set-cookie': 'from=server' }).end(page);
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  return { seen, url: `http://127.0.0.1:${server.address().port}/`, close: () => (server.closeAllConnections(), server.close()) };
}
