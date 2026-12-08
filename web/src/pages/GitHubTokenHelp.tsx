import { useEffect } from 'react';
import { Link, useLocation } from 'react-router-dom';
import { inline } from '../components/chat/Markdown';
import { Notice } from '../components/ui/ui';
import { useMe } from '../lib/auth';
import {
  classicLine,
  featureCoverage,
  FEATURES,
  fineGrainedLine,
  INTRO,
  SUMMARY,
  summaryClassicLine,
  summaryFineGrainedLines,
  type Coverage,
  type TokenFeature,
} from '../lib/githubTokenHelp';

/**
 * `/help/github-token` (docs/ARCHITECTURE.md §10): what each feature needs from the user's GitHub token, from the single
 * source in lib/githubTokenHelp.ts (also docs/GITHUB-TOKEN.md). A classic token's scopes mark what is covered.
 */
export function GitHubTokenHelpPage() {
  const me = useMe();
  const loc = useLocation();
  useEffect(() => {
    document.title = 'GitHub token · Agern';
  }, []);
  useEffect(() => {
    if (loc.hash) document.getElementById(decodeURIComponent(loc.hash.slice(1)))?.scrollIntoView({ block: 'start' });
  }, [loc.hash]);

  // Scopes are known only for a classic token; everything else gets no badges.
  const scopes = me.hasGithubToken && me.githubTokenKind === 'classic' ? me.githubTokenScopes : null;

  return (
    <div className="page page--narrow token-help">
      <h1 className="page-title">GitHub token permissions</h1>
      <p className="muted">{INTRO}</p>
      <p className="small">
        <Link to="/settings#github">Set or replace your token in Settings</Link>
      </p>
      <YourToken scopes={scopes} />

      <section id="summary" className="card th-section" aria-labelledby="th-summary">
        <h2 id="th-summary">A token for everything</h2>
        <div className="th-summary">
          <div>
            <h3>Classic token</h3>
            <p>Scopes: {inline(summaryClassicLine(), 'sc')}</p>
            <p>
              <a href={SUMMARY.classic.url} target="_blank" rel="noreferrer">Create a classic token on GitHub</a>
            </p>
          </div>
          <div>
            <h3>Fine-grained token</h3>
            <ul className="bullets small">
              {summaryFineGrainedLines().map((l, i) => (
                <li key={i}>{inline(l, `sf${i}`)}</li>
              ))}
            </ul>
            <p>
              <a href={SUMMARY.fineGrained.url} target="_blank" rel="noreferrer">Create a fine-grained token on GitHub</a>
            </p>
          </div>
        </div>
        <p className="muted small">{SUMMARY.note}</p>
      </section>

      {FEATURES.map((f) => (
        <FeatureSection key={f.id} feature={f} coverage={featureCoverage(f, scopes)} />
      ))}
    </div>
  );
}

function YourToken({ scopes }: { scopes: string[] | null }) {
  const me = useMe();
  if (!me.hasGithubToken)
    return (
      <Notice title="You have not saved a GitHub token yet.">
        Agern shows no projects until you do. <Link to="/settings#github">Add your token in Settings</Link>.
      </Notice>
    );
  if (me.githubTokenKind === 'classic' && scopes)
    return (
      <Notice title="Your token">
        Classic token with scopes{' '}
        {scopes.length ? scopes.map((s) => <code key={s} className="scope">{s}</code>) : <em>none</em>}. Each section below says whether it covers that feature.
      </Notice>
    );
  return (
    <Notice title="Your token">
      {me.githubTokenKind === 'fine_grained'
        ? 'You use a fine-grained token. GitHub does not tell Agern which permissions it has, so Agern cannot check them here.'
        : 'Agern cannot tell what this token is allowed to do.'}{' '}
      Compare the lists below with the token on GitHub.
    </Notice>
  );
}

function FeatureSection({ feature: f, coverage }: { feature: TokenFeature; coverage: Coverage }) {
  const h = `th-${f.id}`;
  return (
    <section id={f.id} className="card th-section" aria-labelledby={h}>
      <div className="th-head">
        <h2 id={h}>{inline(f.title, `${f.id}t`)}</h2>
        <CoverageBadge coverage={coverage} />
      </div>
      <p>{inline(f.what, `${f.id}w`)}</p>
      <dl className="th-req">
        <dt>Classic</dt>
        <dd>{inline(classicLine(f), `${f.id}c`)}</dd>
        <dt>Fine-grained</dt>
        <dd>{inline(fineGrainedLine(f), `${f.id}f`)}</dd>
        <dt>If missing</dt>
        <dd>{inline(f.ifMissing, `${f.id}m`)}</dd>
      </dl>
    </section>
  );
}

function CoverageBadge({ coverage: c }: { coverage: Coverage }) {
  if (c.state === 'unknown') return null;
  const scopes = (list: string[]) =>
    list.map((s, i) => (
      <span key={s}>
        {i ? ' + ' : ''}
        <code>{s}</code>
      </span>
    ));
  return (
    <div className="th-coverage" data-coverage={c.state}>
      {c.state === 'covered' && <span className="pill pill--pass th-badge"><span aria-hidden>✓</span> Your token covers this</span>}
      {c.state === 'public_only' && <span className="pill th-badge th-badge--warn">Public repositories only: add {scopes(['repo'])}</span>}
      {c.state === 'missing' && <span className="pill pill--fail th-badge"><span aria-hidden>✕</span> Not covered: add {scopes(c.missing)}</span>}
      {c.state === 'covered' && c.missingRecommended.length > 0 && <span className="muted small">Recommended: add {scopes(c.missingRecommended)}</span>}
    </div>
  );
}
