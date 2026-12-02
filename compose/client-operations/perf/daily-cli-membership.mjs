import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { join } from 'node:path';

export const dailyMembershipIds = [
    'workspace.member.list', 'workspace.member.set-role', 'workspace.member.remove',
    'workspace.invite.create', 'workspace.invite.preview', 'workspace.invite.accept',
];

export function buildDailyMembershipScenarios({ work, run, workspace, fixture, password, ownerEmail }) {
    return Object.fromEntries(dailyMembershipIds.map(id => {
        let target;
        let name;
        let invite;
        let recipient;
        let member;
        let witness;
        let options;
        const listing = () => run(['workspace', 'member', 'list', '--workspace', target]);
        const makeInvite = role => run(['workspace', 'invite', 'create', '--workspace', target, '--role', role]);
        async function register() {
            const suffix = randomBytes(8).toString('hex');
            const state = join(work, 'member-' + suffix);
            const email = 'member-' + suffix + '@example.test';
            const session = await run(['auth', 'register', '--email', email, '--password-stdin'], { state, stdin: password });
            assert.equal(session.user.email, email);
            return { state, email };
        }
        async function addMember(role) {
            const user = await register();
            const { token } = await makeInvite(role);
            const accepted = await run(['workspace', 'invite', 'accept', token], { state: user.state });
            assert.ok(accepted.workspaces.some(item => item.id === target && item.role === role));
            return user;
        }
        function checkMembers(value, removed = false, role = 'viewer') {
            assert.equal(value.workspace.id, target);
            assert.equal(value.workspace.name, name);
            assert.ok(value.members.some(item => item.email === ownerEmail && item.is_self && item.role === 'admin'));
            const selected = value.members.filter(item => item.email === recipient.email);
            assert.equal(selected.length, removed ? 0 : 1);
            if (!removed) assert.equal(selected[0].role, role);
            assert.ok(value.members.some(item => item.email === witness.email && item.role === 'editor'));
        }
        const scenario = {
            fixture,
            async setup() {
                options = undefined;
                name = 'Synthetic household ' + randomBytes(6).toString('hex');
                target = (await run(['workspace', 'create', '--name', name])).active_workspace_id;
                assert.ok(target && target !== workspace);
                if (id === 'workspace.invite.create') return ['workspace', 'invite', 'create', '--workspace', target, '--role', 'viewer'];
                if (id === 'workspace.invite.preview' || id === 'workspace.invite.accept') {
                    invite = await makeInvite('viewer');
                    if (id === 'workspace.invite.preview')
                        return ['workspace', 'invite', 'preview', invite.token];
                    recipient = await register();
                    options = { state: recipient.state };
                    return ['workspace', 'invite', 'accept', invite.token];
                }
                recipient = await addMember('viewer');
                witness = await addMember('editor');
                const before = await listing();
                checkMembers(before);
                member = before.members.find(item => item.email === recipient.email);
                if (id === 'workspace.member.list') return ['workspace', 'member', 'list', '--workspace', target];
                if (id === 'workspace.member.set-role')
                    return ['workspace', 'member', 'set-role', member.user_id, '--workspace', target, '--role', 'editor'];
                return ['workspace', 'member', 'remove', member.user_id, '--workspace', target];
            },
            options: () => options,
            verify(value) {
                if (id === 'workspace.member.list') checkMembers(value);
                else if (id === 'workspace.member.set-role') checkMembers(value, false, 'editor');
                else if (id === 'workspace.member.remove') assert.equal(value.ok, true);
                else if (id === 'workspace.invite.accept') {
                    assert.equal(value.user.email, recipient.email);
                    assert.equal(value.workspaces.filter(item => item.id === target && item.role === 'viewer').length, 1);
                } else if (id === 'workspace.invite.preview') {
                    assert.equal(value.valid, true);
                    assert.equal(value.workspace.name, name);
                    assert.equal(value.role, 'viewer');
                } else {
                    assert.equal(value.role, 'viewer');
                    assert.ok(value.token && value.expires_in_days > 0);
                }
            },
            async finish(value) {
                if (id.startsWith('workspace.member.') && id !== 'workspace.member.list') {
                    const removed = id === 'workspace.member.remove';
                    checkMembers(await listing(), removed, 'editor');
                    const session = await run(['auth', 'status'], { state: recipient.state });
                    assert.equal(session.workspaces.filter(item => item.id === target && item.role === 'editor').length, removed ? 0 : 1);
                }
                if (id === 'workspace.invite.create') {
                    const preview = await run(['workspace', 'invite', 'preview', value.token]);
                    assert.equal(preview.workspace.name, name);
                    assert.equal(preview.role, 'viewer');
                }
                if (id === 'workspace.invite.preview') assert.equal((await listing()).members.length, 1);
                if (id === 'workspace.invite.accept')
                    assert.equal((await listing()).members.filter(item => item.email === recipient.email && item.role === 'viewer').length, 1);
                const left = await run(['workspace', 'delete', '--workspace', target, '--confirm-name', name]);
                assert.ok(left.workspaces.every(item => item.id !== target));
                await run(['workspace', 'use', workspace]);
            },
            writes() {
                if (id === 'workspace.invite.create') return [{ method: 'POST', path: '/api/v1/auth/invitations' }];
                if (id === 'workspace.invite.accept')
                    return [{ method: 'POST', path: '/api/v1/auth/invitations/' + encodeURIComponent(invite.token) + '/accept' }];
                if (id === 'workspace.member.set-role' || id === 'workspace.member.remove') return [{
                    method: id === 'workspace.member.set-role' ? 'PUT' : 'DELETE',
                    path: '/api/v1/auth/members/' + encodeURIComponent(member.user_id),
                }];
                return [];
            },
        };
        return [id, scenario];
    }));
}
