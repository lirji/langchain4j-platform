import { expect, it } from 'vitest'
import { graph } from './taskGraph'

it('保留精确条件并拒绝未知值和多来源', () => {
  const tasks = [{id:'a', description:'订单'}, {id:'b', description:'补充'}]
  const check = (whenOutcome: string, dependsOn = ['a']) =>
    graph(JSON.stringify([...tasks, {id:'c', description:'分支', dependsOn, whenOutcome}]))
  expect(check('NO_DATA').tasks[2]?.whenOutcome).toBe('NO_DATA')
  expect(check('SUCCESS').levels).toHaveLength(2)
  expect(check('DONE').error).toBeTruthy()
  expect(check('SUCCESS', ['a','b']).error).toBeTruthy()
})
