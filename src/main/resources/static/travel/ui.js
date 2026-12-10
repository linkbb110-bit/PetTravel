export function node(tag, attrs = {}, ...children) {
    const element = document.createElement(tag);
    for (const [name, value] of Object.entries(attrs)) {
        if (name === 'class') element.className = value;
        else if (name.startsWith('on')) element.addEventListener(name.slice(2).toLowerCase(), value);
        else if (value !== undefined && value !== false) element.setAttribute(name, value === true ? '' : value);
    }
    element.append(...children.filter(child => child !== false && child !== null && child !== undefined));
    return element;
}

export function button(label, action, variant = 'secondary') {
    return node('button', { type: 'button', class: 'button ' + variant, onClick: action }, label);
}

export function link(label, href, variant = 'secondary') {
    return node('a', { class: 'button ' + variant, href }, label);
}

export function field(label, input) {
    return node('label', { class: 'field' }, node('span', {}, label), input);
}

export function input(name, attrs = {}) {
    return node('input', { name, ...attrs });
}

export function option(value, label, selected = false) {
    return node('option', { value, selected }, label);
}

export function form(fields, submitLabel, onSubmit) {
    const feedback = node('p', { class: 'form-error', role: 'alert', hidden: true });
    const submit = node('button', { class: 'button primary', type: 'submit' }, submitLabel);
    const formElement = node('form', { class: 'form-stack' }, ...fields, feedback,
        node('div', { class: 'actions' }, submit));
    formElement.addEventListener('submit', async event => {
        event.preventDefault();
        if (submit.disabled) return;
        submit.disabled = true;
        submit.textContent = '处理中…';
        feedback.hidden = true;
        try {
            await onSubmit(Object.fromEntries(new FormData(formElement)));
        } catch (error) {
            if (error.name !== 'AbortError') {
                feedback.textContent = error.message;
                feedback.hidden = false;
            }
        } finally {
            submit.disabled = false;
            submit.textContent = submitLabel;
        }
    });
    return formElement;
}

export function empty(title, message, action = null) {
    return node('div', { class: 'empty' }, node('h3', {}, title), node('p', {}, message), action);
}

export function heading(title, detail = null, action = null, level = 'h1') {
    return node('div', { class: 'page-heading' },
        node('div', {}, node(level, {}, title), detail && node('p', {}, detail)),
        action);
}

export function price(value) {
    return '¥' + new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 2 }).format(value);
}
