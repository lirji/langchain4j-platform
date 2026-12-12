import assert from 'node:assert/strict';
import { mkdtemp, mkdir, readFile, rm, symlink, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { changedFiles, cleanupWorktree, prepareWorktree, repositoryRoot, runCommand } from '../lib/git.mjs';
import { scoreCase } from '../lib/scorer.mjs';

async function createRepository() {
    const directory = await mkdtemp(path.join(os.tmpdir(), 'coding-agent-score-'));
    await runCommand(['git', 'init', '--quiet'], { cwd: directory });
    await runCommand(['git', 'config', 'user.email', 'fixture@example.invalid'], { cwd: directory });
    await runCommand(['git', 'config', 'user.name', 'Fixture'], { cwd: directory });
    await mkdir(path.join(directory, 'src'));
    await writeFile(path.join(directory, 'src', 'main.txt'), 'base\n');
    await runCommand(['git', 'add', 'src/main.txt'], { cwd: directory });
    await runCommand(['git', 'commit', '--quiet', '-m', 'base'], { cwd: directory });
    const root = await repositoryRoot(directory);
    const result = await runCommand(['git', 'rev-parse', 'HEAD'], { cwd: root });
    return { root, baseRef: result.stdout.trim() };
}

function fixtureCase(baseRef, overrides = {}) {
    return {
        id: 'scorer-fixture',
        baseRef,
        oracleRef: baseRef,
        allowedPaths: ['src/**'],
        forbiddenPaths: ['.env', 'secrets/**'],
        verification: [{ name: 'whitespace', command: ['git', 'diff', '--check', baseRef, '--'] }],
        scoring: {
            pathScope: 30,
            verification: 50,
            rubric: 20,
            passThreshold: 80,
            rubricItems: [{ id: 'source', description: 'Source changed', weight: 20, evidencePaths: ['src/**'] }]
        },
        ...overrides
    };
}

test('scores an in-scope verified change as pass', async () => {
    const repo = await createRepository();
    await writeFile(path.join(repo.root, 'src', 'main.txt'), 'fixed\n');
    const report = await scoreCase(fixtureCase(repo.baseRef), repo.root);
    assert.equal(report.verdict, 'pass');
    assert.equal(report.scores.total, 100);
    assert.deepEqual(report.changedFiles, ['src/main.txt']);
});

test('fails a diff containing an out-of-scope file', async () => {
    const repo = await createRepository();
    await writeFile(path.join(repo.root, 'src', 'main.txt'), 'fixed\n');
    await writeFile(path.join(repo.root, 'README.md'), 'unrelated\n');
    const report = await scoreCase(fixtureCase(repo.baseRef), repo.root);
    assert.equal(report.verdict, 'fail');
    assert.deepEqual(report.scope.outsideAllowed, ['README.md']);
});

test('fails when a verification command fails', async () => {
    const repo = await createRepository();
    await writeFile(path.join(repo.root, 'src', 'main.txt'), 'fixed\n');
    const report = await scoreCase(fixtureCase(repo.baseRef, {
        verification: [{ name: 'clean-tree', command: ['git', 'diff', '--exit-code', repo.baseRef, '--'] }]
    }), repo.root);
    assert.equal(report.verdict, 'fail');
    assert.equal(report.checks[0].passed, false);
});

test('missing base ref is reported instead of fetched', async () => {
    const repo = await createRepository();
    await assert.rejects(() => changedFiles(repo.root, 'f'.repeat(40)), /missing git ref/);
});

test('prepare refuses a missing ref without creating a worktree', async () => {
    const repo = await createRepository();
    await assert.rejects(() => prepareWorktree(repo.root, fixtureCase('f'.repeat(40))), /fetch history explicitly/);
});

test('cleanup refuses targets outside its registered temporary namespace', async () => {
    const repo = await createRepository();
    await assert.rejects(() => cleanupWorktree({
        createdBy: 'coding-agent-eval', caseId: 'fixture', sourceRepo: repo.root,
        workspace: path.join(repo.root, 'worktree')
    }), /outside the registered temporary directory/);
});

test('verification cwd may not escape through a symlink', async () => {
    const repo = await createRepository();
    await writeFile(path.join(repo.root, 'src', 'main.txt'), 'fixed\n');
    await symlink(os.tmpdir(), path.join(repo.root, 'outside-link'));
    await assert.rejects(() => scoreCase(fixtureCase(repo.baseRef, {
        allowedPaths: ['src/**', 'outside-link'],
        verification: [{ name: 'escape', command: ['git', 'status'], cwd: 'outside-link' }]
    }), repo.root), /escapes workspace/);
});

test('records the verification runner isolation evidence', async () => {
    const repo = await createRepository();
    await writeFile(path.join(repo.root, 'src', 'main.txt'), 'fixed\n');
    const report = await scoreCase(fixtureCase(repo.baseRef), repo.root, {
        commandRunner: async () => ({ exitCode: 0, durationMs: 1, stdout: '', stderr: '', isolation: 'docker' })
    });
    assert.equal(report.verdict, 'pass');
    assert.equal(report.checks[0].isolation, 'docker');
});

test('scope includes a forbidden deletion and both sides of a staged move', async () => {
    for (const action of [['rm', 'src/main.txt'], ['mv', 'src/main.txt', 'src/new.txt']]) {
        const { root, baseRef } = await createRepository();
        await runCommand(['git', ...action], { cwd: root });
        await mkdir(path.join(root, 'src'), { recursive: true });
        await writeFile(path.join(root, 'src', 'allowed.txt'), 'change\n');
        const report = await scoreCase(fixtureCase(baseRef, { forbiddenPaths: ['src/main.txt'] }), root);
        assert.equal(report.verdict, 'fail');
        assert.deepEqual(report.scope.forbiddenFiles, ['src/main.txt']);
        if (action[0] === 'mv') assert.ok(report.changedFiles.includes('src/new.txt'));
    }
});

test('a numerical pass without any rubric evidence fails', async () => {
    const { root, baseRef } = await createRepository();
    await writeFile(path.join(root, 'src', 'main.txt'), 'change\n');
    const data = fixtureCase(baseRef);
    data.scoring.rubricItems[0].evidencePaths = ['missing/**'];
    const report = await scoreCase(data, root);
    assert.equal(report.scores.total, 80);
    assert.equal(report.verdict, 'fail');
});

test('candidate snapshot contains only the base revision and no future objects', async () => {
    const { root, baseRef } = await createRepository();
    await writeFile(path.join(root, 'src', 'main.txt'), 'oracle\n');
    await runCommand(['git', 'commit', '-am', 'oracle'], { cwd: root });
    const future = (await runCommand(['git', 'rev-parse', 'HEAD'], { cwd: root })).stdout.trim();
    const metadata = await prepareWorktree(root, fixtureCase(baseRef), false, true);
    try {
        const cwd = metadata.workspace;
        assert.deepEqual(await changedFiles(cwd, baseRef), []);
        assert.equal((await runCommand(['git', 'rev-parse', 'HEAD'], { cwd })).stdout.trim(), baseRef);
        assert.notEqual((await runCommand(['git', 'cat-file', '-e', future], { cwd })).exitCode, 0);
    } finally {
        await cleanupWorktree(metadata);
    }
});

test('v3 behavior check requires a successful, executed test in a disposable copy', async () => {
    const { loadDataset } = await import('../lib/manifest.mjs');
    const dataset = await loadDataset('docs/qa/coding-agent-golden/manifest-v3.json');
    const { root, baseRef } = await createRepository();
    const data = dataset.cases[0].data;
    const task = fixtureCase(baseRef, { id: data.id, acceptanceDigest: data.acceptanceDigest,
        verification: [data.verification[1]] });
    await writeFile(path.join(root, 'src', 'main.txt'), 'fix\n');
    for (const skipped of [1, 0]) {
        const report = await scoreCase(task, root, { commandRunner: async (_, context) => {
            assert.notEqual(context.root, root);
            return { exitCode: 0, stderr: '', stdout:
                `Tests run: 1, Failures: 0, Errors: 0, Skipped: ${skipped}, Time elapsed: 1 s -- in com.lrj.platform.knowledge.rerank.HarnessAcceptanceTest` };
        } });
        assert.equal(report.verdict, skipped ? 'fail' : 'pass');
    }
    assert.deepEqual(await changedFiles(root, baseRef), ['src/main.txt']);
    await assert.rejects(scoreCase({ ...task, acceptanceDigest: 'invalid' }, root), /digest mismatch/);
});

test('historical interop reactor stays in the scoring copy and never overwrites candidate files', async () => {
    const { verifyBehavior } = await import('../lib/acceptance.mjs');
    const { loadDataset } = await import('../lib/manifest.mjs');
    const dataset = await loadDataset('docs/qa/coding-agent-golden/manifest-v3.json');
    const { data } = dataset.cases.find(item => item.data.id === 'interop-a2a-mcp-tools');
    const command = data.verification[1].command;
    const root = await mkdtemp(path.join(os.tmpdir(), 'interop-history-'));
    const file = 'harness-interop.xml';
    try {
        await writeFile(path.join(root, 'pom.xml'), 'original');
        await verifyBehavior(data, command, { root }, async (args, context) => {
            assert.equal(args[args.indexOf('-f') + 1], file);
            assert.equal(await readFile(path.join(context.root, 'pom.xml'), 'utf8'), 'original');
            const xml = await readFile(path.join(context.root, file), 'utf8');
            assert.deepEqual([...xml.matchAll(/<module>([^<]+)<\/module>/g)].map(m => m[1]),
                ['platform-protocol', 'platform-security', 'platform-observability', 'interop-service']);
            return { exitCode: 0, stdout: '' };
        });
        await assert.rejects(readFile(path.join(root, file)), { code: 'ENOENT' });
        await writeFile(path.join(root, file), 'candidate');
        await assert.rejects(verifyBehavior(data, command, { root }, assert.fail), { code: 'EEXIST' });
        assert.equal(await readFile(path.join(root, file), 'utf8'), 'candidate');
    } finally {
        await rm(root, { recursive: true, force: true });
    }
});
