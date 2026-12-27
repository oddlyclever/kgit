// Mocha's 2-second limit per test is too short for a browser on a busy machine: some of these read a repository dozens
// of times over, or write it to the browser's private storage first. A minute is a limit, not a wait.
config.client = config.client || {};
config.client.mocha = Object.assign(config.client.mocha || {}, { timeout: 60000 });
