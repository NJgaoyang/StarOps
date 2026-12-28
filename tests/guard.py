"""No SSH, real scripts, host PIDs or service paths are used."""
import importlib.machinery
import importlib.util
import json
from pathlib import Path
import tempfile
from unittest.mock import patch

loader = importlib.machinery.SourceFileLoader("guard", "deploy/guard/starops-guard")
g = importlib.util.module_from_spec(importlib.util.spec_from_loader("guard", loader))
loader.exec_module(g)


def reject(fn):
    try:
        fn()
    except ValueError:
        return
    raise AssertionError('unapproved request passed')


with tempfile.TemporaryDirectory() as tmp, patch.object(g.os, "getuid", return_value=111), \
     patch.object(g.subprocess, "run", side_effect=AssertionError):
    g.STATE = Path(tmp)
    (g.STATE / 'sample').touch()
    q = dict(node=dict(kind="BE", engineId="one", engineVersion="3.3.22-test"),
             cluster="1", task="2", epoch=3, dispatchKey="a"*64, phase="DRAIN", seq=1,
             planHash="c"*64, approval={"approvalId": "test"}, drainTimeoutSec=30,
             issuedMs=g.now(), deadlineMs=g.now()+5000)
    cfg = dict(enabled=True, uid=111, cluster="1", node=q["node"], dataDir=tmp,
               device=g.STATE.stat().st_dev, inode=g.STATE.stat().st_ino)
    proof = dict(q,identityMatches=True, fenced=True, mounts=True, approved=True,
                 trafficBlocked=True, drainConfirmed=True, allSourcesCovered=True,
                 topologyPolicyPassed=True, expiresMs=g.now()+5000)
    g.trusted=lambda path:json.dumps(dict(proof, observedMs=g.now())).encode()
    assert g.handle(q,cfg,{})['drainConfirmed']
    old = json.loads((g.STATE/'receipt').read_text())
    reject(lambda:g.handle(q,cfg,old))
    reject(lambda:g.handle(dict(q,epoch=2),cfg,old))
    reject(lambda:g.handle(dict(q,phase='KILL'),cfg,old))
    reject(lambda:g.handle(dict(q,phase='STOP',stopMechanism='force'),cfg,old))
    reject(lambda:g.handle(dict(q,deadlineMs=g.now()-1),cfg,old))
    reject(lambda:g.handle(q,dict(cfg,inode=0),{}))
    reject(lambda:g.handle(q,dict(cfg,enabled=False),{}))
    reject(lambda:g.handle(dict(q,planHash="b"*64),cfg,{}))
    assert g.handle(dict(q,reconcile=True),cfg,old)['reconciled']
    assert old == json.loads((g.STATE/'receipt').read_text())
    reject(lambda:g.handle(dict(q,reconcile=True,dispatchKey="b"*64),cfg,old))
    proof["fenced"]=False
    reject(lambda:g.handle(dict(q,reconcile=True),cfg,old))
    print("T34 SR16-SR18 SR24 isolated guard verified DRAIN and read-only reconciliation.")
    print("Rejected replay, stale epoch, invalid command, invalid STOP, expiry, inode, disabled, plan change, key change and missing fence. No subprocess or SSH.")
