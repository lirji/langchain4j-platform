import { cp, lstat, mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import os from 'node:os';
import path from 'node:path';
import { ValidationError } from './manifest.mjs';

// 只装入评分器随附且摘要匹配的测试，候选目录与清单均不能指定任意代码路径。
export async function acceptanceFixture(id, digest) {
    if (!/^[a-z0-9-]+$/.test(id)) throw new ValidationError('invalid acceptance id');
    const source = await readFile(new URL('../acceptance/' + id + '.java.txt', import.meta.url), 'utf8');
    if ('sha256:' + createHash('sha256').update(source).digest('hex') !== digest) {
        throw new ValidationError('acceptance fixture digest mismatch: ' + id);
    }
    return source;
}

export async function verifyBehavior(data, command, context, runner) {
    const source = await acceptanceFixture(data.id, data.acceptanceDigest);
    const module = command[command.indexOf('-pl') + 1];
    if (command[0] !== 'mvn' || !/^[a-z-]+-service$/.test(module)) {
        throw new ValidationError('expected a single Maven service for acceptance');
    }
    const root = await mkdtemp(path.join(os.tmpdir(), 'coding-agent-acceptance-'));
    try {
        await cp(context.root, root, { recursive: true, filter: async file => {
            if (['.git', 'target', 'node_modules'].includes(path.basename(file))) return false;
            if ((await lstat(file)).isSymbolicLink()) throw new ValidationError('symlink in acceptance workspace');
            return true;
        } });
        const pkg = source.match(/^package ([a-z.]+);/)[1].split('.');
        const dir = path.join(root, module, 'src/test/java', ...pkg);
        await mkdir(dir, { recursive: true });
        await writeFile(path.join(dir, 'HarnessAcceptanceTest.java'), source, { flag: 'wx' });
        const result = await runner(command, { ...context, root, cwd: root });
        // 上游模块允许没有该测试，但目标模块必须实际执行且没有跳过。
        const evidence = /Tests run: 1, Failures: 0, Errors: 0, Skipped: 0.* -- in [a-z.]+HarnessAcceptanceTest\b/;
        return { ...result, behaviorVerified: result.exitCode === 0 && evidence.test(result.stdout) };
    } finally {
        await rm(root, { recursive: true, force: true });
    }
}
