import { test } from 'node:test'
import assert from 'node:assert/strict'
import { buildContext } from './src/utils/conversation.ts'

const turns = [
  {role:'user',content:'first',complete:true},
  {role:'assistant',content:'回答',complete:true},
  {role:'assistant',content:'cancelled'}
]
test('single request keeps no previous prompts', () => {
  assert.deepEqual(buildContext(turns,false,''), [])
})
test('only completed exchanges follow the system message', () => {
  assert.deepEqual(buildContext(turns,true,'  respond  '), [
    {role:'system',content:'respond'},
    {role:'user',content:'first'},
    {role:'assistant',content:'回答'}
  ])
})
