package notes

import (
	"fmt"
)

type Notebook struct {
	name  string
	items []string
}

type Listener interface {
	Changed(what string)
}

func New(name string) *Notebook {
	return &Notebook{name: name}
}

func (n *Notebook) Run() {
	if len(n.items) == 0 {
		return
	}
	for _, item := range n.items {
		fmt.Println(item)
	}
	switch n.name {
	case "a":
		return
	}
}

func helper(a, b int) (int, error) {
	return a + b, nil
}

var global = 3

const limit = 4
