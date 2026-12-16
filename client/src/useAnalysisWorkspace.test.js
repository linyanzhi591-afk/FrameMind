import assert from 'node:assert/strict'
import test, { beforeEach } from 'node:test'
import { useAnalysisWorkspace } from './useAnalysisWorkspace.js'
import { clearAuthToken, setAuthToken } from './api.js'

const item = { id: 7, filename: 'sample.mp4' }
const json = data => Response.json({ code: 0, message: 'success', data })
const deferred = () => {
  let resolve
  const promise = new Promise(done => { resolve = done })
  return { promise, resolve }
}

beforeEach(() => {
  const storage = new Map()
  globalThis.localStorage = {
    getItem: key => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: key => storage.delete(key)
  }
  setAuthToken('token')
})

function setup() {
  const starts = []
  const workspace = useAnalysisWorkspace({
    demoMode: false,
    taskStreams: { has: () => false, start: (...args) => starts.push(args), stopMedia() {} },
    showMessage() {}, refreshMediaList: async () => {}, findMediaItem: () => item
  })
  return { ...workspace, starts }
}

test('旧文本按需补转，事件和重新打开时均保留句级时间并加载视频', async () => {
  const lines = [{ startMs: 42345, endMs: 45100, text: '二叉树' }]
  let status = { state: 'COMPLETED', result: '旧文本', canRetimestamp: true }
  let submissions = 0
  let playback = 0
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/transcription-status')) return json(status)
    if (url.startsWith('/analysis/transcribe?')) submissions++
    if (url.startsWith('/media/playback')) {
      playback++
      return json('https://example.invalid/video')
    }
    return json(null)
  }
  const workspace = setup()
  await workspace.transcribe(item.id)
  assert.equal(workspace.sidebar.value.content, '旧文本')
  assert.equal(workspace.sidebar.value.canRetimestamp, true)
  assert.equal(submissions, 0)
  await workspace.transcribe(item.id, true)
  assert.equal(submissions, 1)
  status = { state: 'COMPLETED', result: '二叉树', sentences: lines }
  await workspace.starts[0][4](status)
  assert.deepEqual(workspace.sidebar.value.sentences, lines)
  await workspace.transcribe(item.id)
  assert.deepEqual(workspace.sidebar.value.sentences, lines)
  assert.equal(playback, 2)
  assert.equal(submissions, 1)
})

test('late history cannot replace a new submission and old metadata is cleared', async () => {
  const history = deferred()
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-status')) return history.promise
    if (url.startsWith('/media/playback')) return json('https://example.com/video.mp4')
    return json(null)
  }
  const workspace = setup()
  const opening = workspace.openAgent(item)
  workspace.sidebar.value.plan = { tasks: ['old plan'] }
  workspace.sidebar.value.evaluation = { criticPassed: true }
  workspace.sidebar.value.feedback = 1
  await workspace.submitAgent()
  history.resolve(json({ state: 'COMPLETED', result: 'old result' }))
  await opening
  assert.equal(workspace.sidebar.value.mode, 'result')
  assert.equal(workspace.sidebar.value.content, '')
  assert.equal(workspace.sidebar.value.evaluation, null)
  assert.equal(workspace.sidebar.value.feedback, null)
  assert.equal(workspace.sidebar.value.plan, null)
  assert.equal(workspace.starts.length, 1)
})

test('logout during submission cannot restart task streams', async () => {
  const submission = deferred()
  globalThis.fetch = async url => url.startsWith('/analysis/ai?')
    ? submission.promise : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  const submitting = workspace.submitAgent()
  clearAuthToken()
  workspace.resetWorkspace()
  submission.resolve(json(null))
  await submitting
  assert.equal(workspace.starts.length, 0)
  assert.equal(workspace.sidebar.value.mediaId, null)
})

test('terminal stream errors return the analysis panel to a visible retry state', async () => {
  globalThis.fetch = async () => json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  await workspace.submitAgent()
  const onError = workspace.starts[0][5]
  onError(new Error('没有权限读取任务'), 1, true)
  assert.equal(workspace.sidebar.value.loading, false)
  assert.equal(workspace.sidebar.value.mode, 'compose')
  assert.equal(workspace.sidebar.value.error, '没有权限读取任务')
})

test('closing an evidence search releases its busy state and discards the late result', async () => {
  const evidence = deferred()
  globalThis.fetch = async url => url.startsWith('/analysis/evidence-search')
    ? evidence.promise : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = 'queue'
  const searching = workspace.searchEvidence()
  workspace.closeSidebar()
  assert.equal(workspace.sidebar.value.evidenceLoading, false)
  evidence.resolve(json([{ snippet: 'late result' }]))
  await searching
  assert.deepEqual(workspace.sidebar.value.evidenceResults, [])
})

test('switching panels while transcription is submitted keeps its background stream', async () => {
  const submission = deferred()
  let submitted
  const started = new Promise(resolve => { submitted = resolve })
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/transcribe?')) {
      submitted()
      return submission.promise
    }
    return json({ state: 'NOT_STARTED' })
  }
  const workspace = setup()
  const transcribing = workspace.transcribe(item.id)
  await started
  await workspace.openAgent({ id: 8, filename: 'another.mp4' })
  submission.resolve(json(null))
  await transcribing
  assert.equal(workspace.sidebar.value.mediaId, 8)
  assert.equal(workspace.starts.length, 1)
  assert.equal(workspace.starts[0][0], 7)
  assert.equal(workspace.starts[0][1], 'text')
})

test('追问超出预算时在面板内提示并保留问题，重试成功后只追加一次答案', async () => {
  const retry = deferred()
  let attempts = 0
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/analysis-status')) return json({ state: 'COMPLETED', result: '原报告' })
    if (!url.startsWith('/analysis/follow-up')) return json(null)
    attempts++
    return attempts === 1
      ? Response.json({ code: 422, message: '超过最大 Token 预算', data: null }, { status: 422 })
      : retry.promise
  }
  const workspace = setup()
  await workspace.openAgent(item)
  const panel = workspace.sidebar.value
  panel.followUp = '哪一段？'
  await workspace.submitFollowUp()
  assert.match(panel.followUpError, /超过最大 Token 预算/)
  assert.equal(panel.followUpLoading, false)
  assert.equal(panel.followUp, '哪一段？')
  assert.equal(panel.content, '原报告')
  const asking = workspace.submitFollowUp()
  assert.equal(panel.followUpError, '')
  assert.equal(panel.followUpLoading, true)
  await workspace.submitFollowUp()
  retry.resolve(json('见 01:23'))
  await asking
  assert.equal(attempts, 2)
  assert.equal(panel.followUpLoading, false)
  assert.equal(panel.followUp, '')
  assert.equal(panel.content, '原报告\n\n## 追问\n哪一段？\n\n见 01:23')
})

test('追问空响应不清空问题或写入空答案', async () => {
  globalThis.fetch = async url => url.startsWith('/analysis/analysis-status')
    ? json({ state: 'COMPLETED', result: '原报告' }) : json('  ')
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.followUp = '怎么做？'
  await workspace.submitFollowUp()
  assert.match(workspace.sidebar.value.followUpError, /未收到回答/)
  assert.equal(workspace.sidebar.value.followUp, '怎么做？')
  assert.equal(workspace.sidebar.value.content, '原报告')
})

test('a late follow-up from the previous plan cannot append to a revision of the same goal', async () => {
  const answer = deferred()
  globalThis.fetch = async url => {
    if (url.startsWith('/analysis/follow-up')) return answer.promise
    if (url.startsWith('/analysis/analysis-status')) return json({ state: 'COMPLETED', result: 'old report' })
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.followUp = 'old plan question'
  const asking = workspace.submitFollowUp()
  workspace.sidebar.value.planDraft = ['new task']
  await workspace.rerunWithPlan()
  answer.resolve(json('late old answer'))
  await asking
  assert.equal(workspace.sidebar.value.content, '')
  assert.equal(workspace.sidebar.value.loading, true)
  assert.equal(workspace.sidebar.value.followUpLoading, false)
  assert.equal(workspace.sidebar.value.rerunLoading, false)
})
