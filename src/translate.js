// Bridges what Playwright and Puppeteer expect from a BiDi browser and what Ladybird offers:
//
// - Sandboxes. Ladybird has none, so sandboxed scripts run in the page's own realm, under a made-up
//   realm id ("1.2~sandbox name") that keeps the client's bookkeeping intact.
// - User contexts. Ladybird has only "default". The first one a client creates is that context under
//   another name; a second one is refused, because it would not be isolated.
// - History navigation. Ladybird reports it as committed without ever reporting it as started.

/** Commands that only tune presentation. Ladybird lacks them, and failing would stop every page from opening. */
const IGNORED = new Set([
  'browser.setDownloadBehavior',
  'emulation.setMediaFeaturesOverride',
  'emulation.setScreenOrientationOverride',
  'emulation.setScreenSettingsOverride',
  'emulation.setTouchOverride',
]);

export function translate(session, sendToClient) {
  /** frame -> { realm, origin, userContext, sandboxes: Set of names } */
  const frames = new Map();
  const warned = new Set();
  let alias; // the client's name for the default user context
  const aliasTabs = new Set();
  const started = new Set(); // navigation ids

  const event = (method, params) => sendToClient({ type: 'event', method, params });
  const userContextOf = context => (alias && aliasTabs.has(context) ? alias : 'default');

  function enterSandbox(context, name) {
    const frame = frames.get(context);
    if (!frame || frame.sandboxes.has(name)) return;
    frame.sandboxes.add(name);
    const { sandboxes, ...realm } = frame;
    event('script.realmCreated', { ...realm, realm: `${frame.realm}~${name}`, sandbox: name });
  }

  const onEvent = ({ method, params }) => {
    if (method === 'browsingContext.contextCreated' && alias && (!params.parent || aliasTabs.has(params.parent))) {
      aliasTabs.add(params.context);
    }
    if (params.userContext) params = { ...params, userContext: userContextOf(params.context) };
    if (method === 'browsingContext.navigationStarted') started.add(params.navigation);
    if (method === 'browsingContext.navigationCommitted' && !started.delete(params.navigation)) {
      event('browsingContext.navigationStarted', params);
    }
    event(method, params);

    if (method === 'script.realmCreated' && params.type === 'window') {
      frames.set(params.context, { ...params, sandboxes: new Set() });
    }
    if (method === 'script.realmDestroyed') {
      for (const [context, frame] of frames) {
        if (frame.realm !== params.realm) continue;
        for (const name of frame.sandboxes) event(method, { realm: `${params.realm}~${name}` });
        frames.delete(context);
      }
    }
  };
  session.on('event', onEvent);

  const renameTree = nodes =>
    nodes.map(node => ({
      ...node,
      userContext: userContextOf(node.context),
      children: node.children && renameTree(node.children),
    }));

  const handlers = {
    'session.new': async () => ({ sessionId: session.id, capabilities: session.capabilities }),
    'session.end': async () => ({}),
    'browser.close': async () => ({}),

    async 'browser.createUserContext'() {
      if (alias) {
        throw Object.assign(
          new Error('Ladybird has one browser context per browser. Launch another browser to get an isolated one.'),
          { code: 'unsupported operation' },
        );
      }
      alias = 'ladybird-context';
      return { userContext: alias };
    },

    async 'browser.getUserContexts'() {
      return { userContexts: ['default', alias].filter(Boolean).map(userContext => ({ userContext })) };
    },

    async 'browser.removeUserContext'() {
      const { contexts } = await session.send('browsingContext.getTree', { maxDepth: 0 });
      for (const { context } of contexts) {
        if (aliasTabs.has(context)) await session.send('browsingContext.close', { context });
      }
      return {};
    },

    async 'browsingContext.getTree'(params) {
      const { contexts } = await session.send('browsingContext.getTree', params);
      return { contexts: renameTree(contexts) };
    },
  };

  async function handle(method, params = {}) {
    if (IGNORED.has(method)) {
      if (!warned.has(method)) console.error(`ladybird-bidi: ignoring ${method}, which Ladybird does not support`);
      warned.add(method);
      return {};
    }
    if (Object.hasOwn(handlers, method)) return handlers[method](params);

    params = { ...params };
    if (params.userContext) params.userContext = 'default';
    if (params.userContexts) params.userContexts = ['default'];

    let sandbox = params.sandbox;
    delete params.sandbox;
    if (params.target) {
      const { sandbox: name, ...target } = params.target;
      sandbox = name;
      if (target.realm) [target.realm, sandbox] = target.realm.split('~');
      params.target = target;
      if (sandbox && target.context) enterSandbox(target.context, sandbox);
    }

    const result = await session.send(method, params);
    if (sandbox && result.realm) return { ...result, realm: `${result.realm}~${sandbox}` };
    if (method === 'browsingContext.create') return { ...result, userContext: userContextOf(result.context) };
    return result;
  }

  return { handle, reply: sendToClient };
}
