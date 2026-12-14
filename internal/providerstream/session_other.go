//go:build !linux

package providerstream

import "errors"

type Registry struct{}
type OfferReply struct {
	SocketName string `json:"socket_name"`
	Nonce      string `json:"nonce"`
}

func NewRegistry() *Registry { return &Registry{} }
func (*Registry) Offer(string, string, Ref) (OfferReply, error) {
	return OfferReply{}, errors.New("provider descriptor transport is unavailable on this platform")
}
func (*Registry) Take(string, string, []Ref, func() bool) (map[string]*Source, error) {
	return nil, errors.New("provider descriptor transport is unavailable on this platform")
}
func (*Registry) Release(string) {}
func (*Registry) Finish(string)  {}
func (*Registry) Close()         {}
