// Package bridgework bounds long runtime commands without blocking the reader
// that admits cancellation and progress commands.
package bridgework

import "sync"

type Pool struct {
	queue chan func()
	wg    sync.WaitGroup
}

func New(workers, capacity int) *Pool {
	if workers < 1 || capacity < 1 {
		panic("invalid bridge worker capacity")
	}
	p := &Pool{queue: make(chan func(), capacity)}
	for i := 0; i < workers; i++ {
		p.wg.Add(1)
		go func() {
			defer p.wg.Done()
			for task := range p.queue {
				task()
			}
		}()
	}
	return p
}

// TrySubmit never blocks the control reader. A false result requires an explicit
// refusal to the caller; the task has not been admitted. One owner submits/closes.
func (p *Pool) TrySubmit(task func()) bool {
	select {
	case p.queue <- task:
		return true
	default:
		return false
	}
}
func (p *Pool) Close() { close(p.queue); p.wg.Wait() }
