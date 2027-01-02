// The official A2A JavaScript SDK against an llm4s A2A server. Usage: node check.mjs <base url>
// Exits 1 if any check fails. The server answers "ask" with a question, "fail" with an error, "sleep:<ms>" late.
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { TaskState } from '@a2a-js/sdk';
import { ClientFactory, ClientFactoryOptions } from '@a2a-js/sdk/client';

const client = await new ClientFactory(ClientFactoryOptions.default).createFromUrl(process.argv[2]);

const message = (text, task) => ({
  tenant: '',
  metadata: undefined,
  configuration: undefined,
  message: {
    messageId: randomUUID(),
    contextId: task?.contextId ?? '',
    taskId: task?.id ?? '',
    role: 1,
    parts: [{ content: { $case: 'text', value: text }, metadata: undefined, filename: '', mediaType: '' }],
    metadata: undefined,
    extensions: [],
    referenceTaskIds: [],
  },
});
const unwrap = (r) => r.payload?.value ?? r;
const answer = (task) => (task.artifacts ?? []).flatMap((a) => a.parts).map((p) => p.content?.value).join('');

async function stream(text, task) {
  const updates = [];
  for await (const e of client.sendMessageStream(message(text, task))) updates.push(e.payload ?? e);
  const states = updates.map((u) => u.value).filter((v) => v?.status);
  const last = states.at(-1);
  return { state: last.status.state, id: last.taskId ?? last.id, contextId: last.contextId, kinds: updates.map((u) => u.$case) };
}

const checks = {
  'reads the agent card': async () => assert.ok((await client.getAgentCard()).name),
  'gets an answer': async () => {
    const task = unwrap(await client.sendMessage(message('hi')));
    assert.equal(task.status.state, TaskState.TASK_STATE_COMPLETED);
    assert.equal(answer(task), 'OK');
  },
  'gets a streamed answer': async () => {
    const r = await stream('hi');
    assert.equal(r.state, TaskState.TASK_STATE_COMPLETED);
    assert.ok(r.kinds.includes('artifactUpdate'), r.kinds.join());
  },
  'keeps a silent stream open': async () => assert.equal((await stream('sleep:7000')).state, TaskState.TASK_STATE_COMPLETED),
  'answers a question': async () => {
    const asked = unwrap(await client.sendMessage(message('ask')));
    assert.equal(asked.status.state, TaskState.TASK_STATE_INPUT_REQUIRED);
    const task = unwrap(await client.sendMessage(message('blue', asked)));
    assert.equal(task.id, asked.id);
    assert.equal(task.status.state, TaskState.TASK_STATE_COMPLETED);
    assert.match(answer(task), /blue/);
  },
  'answers a streamed question': async () => {
    const asked = await stream('ask');
    assert.equal(asked.state, TaskState.TASK_STATE_INPUT_REQUIRED);
    assert.equal((await stream('blue', asked)).state, TaskState.TASK_STATE_COMPLETED);
  },
  'sees a failed run without its internal error': async () => {
    const task = unwrap(await client.sendMessage(message('fail')));
    assert.equal(task.status.state, TaskState.TASK_STATE_FAILED);
    assert.ok(!JSON.stringify(task).includes('secret detail'));
  },
  'cancels a running task': async () => {
    let canceled;
    for await (const e of client.sendMessageStream(message('sleep:8000'))) {
      const v = (e.payload ?? e).value;
      canceled ??= await client.cancelTask({ tenant: '', id: v.id ?? v.taskId, metadata: undefined });
    }
    assert.equal(canceled.status.state, TaskState.TASK_STATE_CANCELED);
  },
  'gets an error for an unknown task': () =>
    assert.rejects(client.getTask({ tenant: '', id: 'nope', historyLength: undefined }), { name: 'TaskNotFoundError' }),
};

const results = await Promise.all(
  Object.entries(checks).map(async ([name, check]) => {
    try { await check(); console.log(`ok   ${name}`); return true; }
    catch (e) { console.log(`FAIL ${name}: ${e.name}: ${e.message}`); return false; }
  }),
);
process.exit(results.every(Boolean) ? 0 : 1);
