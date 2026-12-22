<script>
  import { renderMarkdown } from './markdown.js'
  import { dialogueRows } from './dialogue.js'
  let { note, layer, metadata, markdown, words, marked } = $props()
  const rows = $derived(layer.key === 'original' && !markdown ? dialogueRows(note) : null)
</script>

<div class="reader">
  {#if metadata.title}<h2>{@render marked(metadata.title)}</h2>{/if}
  {#if metadata.about}<div class="about">{@render marked(metadata.about)}</div>{/if}
  {#if markdown}
    <div class="markdown">{@html renderMarkdown(layer.text || '', words)}</div>
  {:else if rows}
    {#each rows as row}
      <p class="turn">{#if row.number || row.name === ''}
          <span class="voice" class:unknown={!row.number} role="img"
            aria-label={row.name || 'Голос не определён'} title={row.name || 'Голос не определён'}>{row.number ?? '?'}</span>{' '}
        {:else if row.name}<strong>{@render marked(row.name)}:</strong>{' '}{/if}{@render marked(row.body)}</p>
    {/each}
  {:else}
    <p>{@render marked(layer.text || '')}</p>
  {/if}
  {#if layer.fresh === false}<div class="hint">Запись изменилась после сохранения этой версии.</div>{/if}
  {#if layer.cut}<div class="about">Заметка очень длинная: здесь её начало, целиком — в телефоне.</div>{/if}
  {#if note.tags?.length}<div class="note-tags">{note.tags.join(' · ')}</div>{/if}
</div>
