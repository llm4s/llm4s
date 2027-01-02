import { LitElement, css, html } from 'lit';
import { JsonRpc } from 'jsonrpc';

class QwcLlm4sTryPrompt extends LitElement {
    static properties = {
        _providers: { state: true },
        _section: { state: true },
        _prompt: { state: true },
        _busy: { state: true },
        _answer: { state: true },
        _error: { state: true }
    };

    static styles = css`
        :host { display: block; padding: 1rem; }
        form { display: grid; gap: .5rem; max-width: 48rem; }
        select, textarea, button { font: inherit; color-scheme: light dark; }
        button { justify-self: start; }
        pre { white-space: pre-wrap; overflow-wrap: anywhere; }
    `;

    constructor() {
        super();
        this._rpc = new JsonRpc(this, false);
        this._providers = null;
        this._section = '';
        this._prompt = '';
        this._busy = false;
        this._answer = null;
        this._error = null;
    }

    connectedCallback() {
        super.connectedCallback();
        this._loadProviders();
    }

    async _loadProviders() {
        try {
            const { result } = await this._rpc.providers();
            this._providers = result;
            this._section = (result.find(provider => provider.defaultProvider) ?? result[0])?.section ?? '';
        } catch {
            this._error = 'Could not load llm4s providers.';
        }
    }

    async _sendPrompt(event) {
        event.preventDefault();
        if (this._busy) return;
        this._busy = true;
        this._answer = null;
        this._error = null;
        try {
            const { result } = await this._rpc.tryPrompt({ section: this._section, prompt: this._prompt });
            this._answer = result.response;
            this._error = result.error;
        } catch {
            this._error = 'Could not send the prompt.';
        } finally {
            this._busy = false;
        }
    }

    _selectProvider(event) {
        this._section = event.target.value;
        this._answer = null;
        this._error = null;
    }

    render() {
        if (this._providers === null) {
            return this._error ? html`<p role="alert">${this._error}</p>` : html`<p role="status">Loading providers…</p>`;
        }
        if (this._providers.length === 0) {
            return html`<p>Configure a chat provider in <code>application.properties</code> to try a prompt.</p>`;
        }
        return html`
            <form @submit=${this._sendPrompt}>
                <label for="provider">Provider section</label>
                <select id="provider" @change=${this._selectProvider} ?disabled=${this._busy}>
                    ${this._providers.map(provider => html`
                        <option value=${provider.section} ?selected=${provider.section === this._section}>
                            ${provider.section} (${provider.provider} / ${provider.model})
                            ${provider.defaultProvider ? ' — default' : ''}
                        </option>`)}
                </select>
                <label for="prompt">Prompt</label>
                <textarea id="prompt" rows="4" required .value=${this._prompt} ?disabled=${this._busy}
                    @input=${event => this._prompt = event.target.value}></textarea>
                <button type="submit" ?disabled=${this._busy || !this._prompt.trim()}>Send prompt</button>
                ${this._busy ? html`<p role="status">Waiting for the provider…</p>` : ''}
                ${this._error ? html`<p role="alert">${this._error}</p>` : ''}
                ${this._answer !== null ? html`<div role="status"><strong>Response</strong><pre>${this._answer}</pre></div>` : ''}
            </form>`;
    }
}

customElements.define('qwc-llm4s-try-prompt', QwcLlm4sTryPrompt);
